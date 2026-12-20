package com.example.wallet.topup;

import com.example.wallet.config.TopUpProperties;
import com.example.wallet.config.TransferProperties;
import com.example.wallet.error.AccountNotAllowedException;
import com.example.wallet.error.BadRequestException;
import com.example.wallet.error.NotFoundException;
import com.example.wallet.error.UnprocessableException;
import com.example.wallet.gateway.GatewayCallbacks;
import com.example.wallet.gateway.GatewayOutcome;
import com.example.wallet.gateway.GatewayUnavailableException;
import com.example.wallet.gateway.PaymentGateway;
import com.example.wallet.gateway.PaymentStatus;
import com.example.wallet.retry.TransientRetry;
import com.example.wallet.transfer.LedgerEntry;
import com.example.wallet.transfer.LedgerEntryRepository;
import com.example.wallet.transfer.RequestHash;
import com.example.wallet.user.AccountPolicy;
import com.example.wallet.user.User;
import com.example.wallet.user.UserRepository;
import com.example.wallet.wallet.Wallet;
import com.example.wallet.wallet.WalletRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Top-up = load money from a card/UPI into the wallet. Unlike a transfer it can't finish inside one
 * DB transaction, because the money comes from outside and its result arrives later:
 *
 * <pre>
 *   POST /topups ── tx1: claim key, INSERT row PENDING ── COMMIT ── gateway.charge() ──▶ 202 PENDING
 *
 *   later, one of:
 *     callback CAPTURED ── tx2: PENDING→SUCCESS, lock wallet, credit, ledger ── COMMIT
 *     callback DECLINED ── tx2: PENDING→FAILED (DECLINED)
 *     nothing for 60s   ── reconcile: ask the gateway what really happened (gateway.status)
 *                          CAPTURED   → credit, as if the callback had arrived
 *                          DECLINED   → FAILED (DECLINED)
 *                          NOT_FOUND  → FAILED (TIMED_OUT): the charge never reached them, no money taken
 *                          PROCESSING / unreachable → stay PENDING, ask again next sweep
 *                          CAPTURED but credit crashes → FAILED (CREDIT_FAILED) + refund
 *     CAPTURED after FAILED ── no credit, refund
 *
 *   "+ refund" always means: refund_status = PENDING written in the SAME transaction as FAILED, then
 *   RefundService pays it back after commit and keeps retrying until the gateway confirms.
 * </pre>
 *
 * The one rule that makes the races safe: every status change is a compare-and-set,
 * {@code UPDATE … WHERE id = ? AND status = 'PENDING'}. Only one writer can ever move a row out of
 * PENDING. Whoever comes second updates 0 rows and knows it lost.
 *
 * Transactions are explicit (TransactionTemplate) so that (a) the gateway is called AFTER tx1
 * commits and never inside a transaction, and (b) TransientRetry can wrap each one from outside.
 */
@Service
public class TopUpService implements GatewayCallbacks {

    private static final Logger log = LoggerFactory.getLogger(TopUpService.class);

    private final UserRepository users;
    private final WalletRepository wallets;
    private final LedgerEntryRepository ledger;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransientRetry retry;
    private final PaymentGateway gateway;
    private final TransferProperties lockProps;
    private final TopUpProperties props;
    private final RefundService refunds;
    private final Clock clock;
    private final PendingTestHook testHook;

    TopUpService(UserRepository users, WalletRepository wallets, LedgerEntryRepository ledger, JdbcTemplate jdbc,
                 TransactionTemplate tx, TransientRetry retry, PaymentGateway gateway, TransferProperties lockProps,
                 TopUpProperties props, RefundService refunds, Clock clock,
                 ObjectProvider<PendingTestHook> testHook) {
        this.users = users;
        this.wallets = wallets;
        this.ledger = ledger;
        this.jdbc = jdbc;
        this.tx = tx;
        this.retry = retry;
        this.gateway = gateway;
        this.lockProps = lockProps;
        this.props = props;
        this.refunds = refunds;
        this.clock = clock;
        this.testHook = testHook.getIfAvailable(() -> PendingTestHook.NONE);
    }

    // =====================================================================================
    // 1. Start a top-up
    // =====================================================================================

    public TopUpResult start(long userId, long amountPaise, String idempotencyKey) {
        if (amountPaise <= 0) {
            throw new BadRequestException("INVALID_AMOUNT", "amountPaise must be greater than 0");
        }
        // Checked before the key is claimed: an over-limit request leaves no row and charges nothing.
        if (amountPaise > props.maxAmountPaise()) {
            throw new UnprocessableException("TOPUP_LIMIT_EXCEEDED", "amountPaise is above the limit for a single top-up (see maxAmountPaise)",
                    Map.of("maxAmountPaise", props.maxAmountPaise()));
        }
        String requestHash = RequestHash.topUp(amountPaise);
        TopUpResult result = retry.run(() -> tx.execute(s -> claimOrReplay(userId, amountPaise, idempotencyKey, requestHash)));
        if (result.replayed()) {
            return result;   // a retry never charges the card again
        }

        // tx1 has COMMITTED. If we crash right here, the row stays PENDING; after 60s reconciliation
        // asks the gateway, hears NOT_FOUND and fails it. Nobody was charged, so that is the safe direction. Charging BEFORE the row
        // existed would be the unsafe one: money taken, no record of why.
        long id = result.response().transactionId();
        try {
            gateway.charge(id, amountPaise);
        } catch (GatewayUnavailableException e) {
            retry.run(() -> tx.execute(s -> finishIfPending(id, "FAILED", "GATEWAY_UNAVAILABLE", clock.instant())));
            log.warn("Top-up failed, gateway unavailable transactionId={}", id);
        }
        return new TopUpResult(load(id).orElseThrow(), false);
    }

    private TopUpResult claimOrReplay(long userId, long amountPaise, String key, String requestHash) {
        setLockTimeout();   // bounds the wait on an identical twin's key, like transfers
        Optional<TopUpResult> previous = replay(userId, key, requestHash);
        if (previous.isPresent()) {
            return previous.get();
        }
        User user = users.findById(userId).orElseThrow(AccountNotAllowedException::inactive);
        AccountPolicy.requireCanTopUp(user);
        long walletId = wallets.findIdByUserId(userId)
                .orElseThrow(() -> new IllegalStateException("User " + userId + " has no wallet"));

        // Same claim as transfers: an identical twin request waits here until we commit, then replays us.
        List<Long> ids = jdbc.queryForList("""
                INSERT INTO transactions (type, status, from_wallet_id, to_wallet_id, amount_paise,
                                          initiated_by, idempotency_key, request_hash, created_at)
                VALUES ('TOPUP', 'PENDING', NULL, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (initiated_by, idempotency_key) DO NOTHING
                RETURNING id""", Long.class,
                walletId, amountPaise, userId, key, requestHash, utc(clock.instant()));
        if (ids.isEmpty()) {
            return replay(userId, key, requestHash)
                    .orElseThrow(() -> new IllegalStateException("Key conflict but no row found"));
        }
        return new TopUpResult(load(ids.getFirst()).orElseThrow(), false);
    }

    /** Unlike a transfer, a replayed top-up shows its CURRENT status: the client polls it until it is final. */
    private Optional<TopUpResult> replay(long userId, String key, String requestHash) {
        List<String[]> rows = jdbc.query(
                "SELECT id, request_hash FROM transactions WHERE initiated_by = ? AND idempotency_key = ?",
                (rs, n) -> new String[] {rs.getString(1), rs.getString(2)}, userId, key);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        if (!rows.getFirst()[1].equals(requestHash)) {   // different amount, or a transfer's key
            throw new UnprocessableException("IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used for a different request. Use a new key.");
        }
        return Optional.of(new TopUpResult(load(Long.parseLong(rows.getFirst()[0])).orElseThrow(), true));
    }

    // =====================================================================================
    // 2. Read (for polling)
    // =====================================================================================

    /** Only the owner can see it. Someone else's id gives 404, not 403, so ids can't be probed. */
    public TopUpResponse get(long userId, long transactionId) {
        return jdbc.query(SELECT_TOPUP + " AND initiated_by = ?", TopUpService::map, transactionId, userId)
                .stream().findFirst()
                .orElseThrow(() -> new NotFoundException("TOPUP_NOT_FOUND", "No such top-up"));
    }

    // =====================================================================================
    // 3. Gateway callback
    // =====================================================================================

    @Override
    public void onPaymentResult(long transactionId, long amountPaise, GatewayOutcome outcome) {
        handleCallback(transactionId, amountPaise, outcome);
    }

    public CallbackResult handleCallback(long transactionId, long amountPaise, GatewayOutcome outcome) {
        CallbackResult result = retry.run(() -> tx.execute(s -> applyCallback(transactionId, amountPaise, outcome)));
        if (result == CallbackResult.LATE_CAPTURE_REFUND_REQUESTED) {
            refunds.attemptNow(transactionId);   // after commit, outside any transaction; retried if it fails
        }
        log.info("Gateway callback transactionId={} outcome={} result={}", transactionId, outcome, result);
        return result;
    }

    private CallbackResult applyCallback(long id, long amountPaise, GatewayOutcome outcome) {
        setLockTimeout();
        Instant now = clock.instant();
        Optional<TopUpResponse> row = load(id);
        if (row.isEmpty()) {
            return CallbackResult.UNKNOWN_TRANSACTION;
        }
        if (row.get().amountPaise() != amountPaise) {
            log.warn("Callback amount mismatch transactionId={} ours={} theirs={}", id, row.get().amountPaise(), amountPaise);
            return CallbackResult.AMOUNT_MISMATCH;
        }

        if (outcome == GatewayOutcome.DECLINED) {
            return finishIfPending(id, "FAILED", "DECLINED", now) ? CallbackResult.MARKED_FAILED : CallbackResult.ALREADY_FINISHED;
        }

        // CAPTURED. Compare-and-set first: this row lock is what the sweeper races against.
        if (!finishIfPending(id, "SUCCESS", null, now)) {
            // Someone else finished it first. Read the committed status. (The UPDATE waited for
            // their commit, so it's final.)
            String status = jdbc.queryForObject("SELECT status FROM transactions WHERE id = ?", String.class, id);
            // The user was told FAILED but the gateway has their money: record the refund we owe, in this
            // transaction. A duplicate late callback finds it already recorded and asks for nothing.
            if ("FAILED".equals(status) && refunds.requestInCurrentTx(id, now)) {
                return CallbackResult.LATE_CAPTURE_REFUND_REQUESTED;
            }
            return CallbackResult.ALREADY_FINISHED;
        }
        testHook.afterCaptureClaimed(id);

        // Only the winner gets here. Lock the wallet row (never loaded before in this tx), credit, ledger.
        long walletId = jdbc.queryForObject("SELECT to_wallet_id FROM transactions WHERE id = ?", Long.class, id);
        Wallet wallet = wallets.lockById(walletId).orElseThrow();
        wallet.credit(amountPaise, now);
        ledger.save(new LedgerEntry(id, walletId, amountPaise, wallet.getBalancePaise(), now));
        return CallbackResult.CREDITED;
    }

    // =====================================================================================
    // 4. Reconcile a stale PENDING top-up (called by PendingTimeoutSweeper, outside any transaction)
    // =====================================================================================

    /**
     * No callback arrived in time, so ask the gateway, the owner of the truth, and act on its answer
     * through the SAME compare-and-set paths a callback uses. A callback racing us is therefore safe:
     * whoever moves the row out of PENDING first wins, the other one sees 0 rows updated.
     *
     * The one thing we never do is fail a row while money might have been taken and nobody would ever
     * refund it. So PROCESSING and "gateway unreachable" leave the row PENDING.
     *
     * @throws GatewayUnavailableException if the gateway can't be asked right now (the sweeper stops its round)
     */
    public ReconcileResult reconcile(long id) {
        Optional<TopUpResponse> row = load(id);
        if (row.isEmpty() || !"PENDING".equals(row.get().status())) {
            return ReconcileResult.ALREADY_FINISHED;
        }
        PaymentStatus status = gateway.status(id);   // outside any transaction, may throw GatewayUnavailable

        ReconcileResult result = switch (status.state()) {
            case PROCESSING -> ReconcileResult.STILL_PENDING;
            case NOT_FOUND -> retry.run(() -> tx.execute(s -> {
                setLockTimeout();
                if (!finishIfPending(id, "FAILED", "TIMED_OUT", clock.instant())) {
                    return ReconcileResult.ALREADY_FINISHED;
                }
                testHook.afterTimeoutClaimed(id);
                return ReconcileResult.TIMED_OUT;
            }));
            case DECLINED -> fromCallback(handleCallback(id, status.amountPaise(), GatewayOutcome.DECLINED));
            case CAPTURED -> reconcileCapture(id, status.amountPaise());
        };
        if (result == ReconcileResult.STILL_PENDING || result == ReconcileResult.NEEDS_REVIEW) {
            log.warn("Top-up unresolved transactionId={} gatewayState={} result={}", id, status.state(), result);
        } else {
            log.info("Top-up reconciled transactionId={} gatewayState={} result={}", id, status.state(), result);
        }
        return result;
    }

    /**
     * The gateway took the money. Credit it; if that keeps failing for a reason a retry can't fix
     * (a bug, an overflow, a missing wallet), give the money back instead of leaving it stuck forever.
     * The failed credit rolled back its whole transaction, so the row is still PENDING and the CAS below
     * can claim it: there is no state where we both credited and refunded.
     */
    private ReconcileResult reconcileCapture(long id, long gatewayAmount) {
        try {
            return fromCallback(handleCallback(id, gatewayAmount, GatewayOutcome.CAPTURED));
        } catch (RuntimeException e) {
            if (isTransient(e)) {
                log.warn("Reconcile credit hit a transient error transactionId={} error={}", id, e.getClass().getSimpleName());
                return ReconcileResult.STILL_PENDING;
            }
            log.error("Reconcile credit failed, refunding transactionId={} error={}", id, e.getClass().getSimpleName());
            boolean won = retry.run(() -> tx.execute(s -> {
                setLockTimeout();
                Instant now = clock.instant();
                // FAILED and "refund owed" commit together, or neither does.
                return finishIfPending(id, "FAILED", "CREDIT_FAILED", now) && refunds.requestInCurrentTx(id, now);
            }));
            if (!won) {
                return ReconcileResult.ALREADY_FINISHED;
            }
            refunds.attemptNow(id);   // after commit; RefundService retries if this fails
            return ReconcileResult.CREDIT_FAILED_REFUND_REQUESTED;
        }
    }

    /** DB trouble that may go away by itself: keep the row PENDING and try again next sweep. */
    private static boolean isTransient(RuntimeException e) {
        return e instanceof TransientDataAccessException
                || e instanceof RecoverableDataAccessException
                || e instanceof DataAccessResourceFailureException;
    }

    private static ReconcileResult fromCallback(CallbackResult r) {
        return switch (r) {
            case CREDITED -> ReconcileResult.CREDITED;
            case MARKED_FAILED -> ReconcileResult.DECLINED;
            case ALREADY_FINISHED, LATE_CAPTURE_REFUND_REQUESTED, UNKNOWN_TRANSACTION -> ReconcileResult.ALREADY_FINISHED;
            case AMOUNT_MISMATCH -> ReconcileResult.NEEDS_REVIEW;
        };
    }

    /**
     * THE compare-and-set. Moves a row out of PENDING only if it is still PENDING.
     *
     * In Postgres (READ COMMITTED), if another transaction has already updated this row and not
     * committed, our UPDATE waits. When they commit, Postgres re-checks {@code status = 'PENDING'}
     * against the NEW row: it's false now, so we update 0 rows. That re-check is what makes
     * "exactly one winner" hold even at the same microsecond.
     */
    boolean finishIfPending(long id, String status, String failureReason, Instant at) {
        return jdbc.update("""
                UPDATE transactions SET status = ?, failure_reason = ?, completed_at = ?
                 WHERE id = ? AND status = 'PENDING'""",
                status, failureReason, utc(at), id) == 1;
    }

    // =====================================================================================

    private static final String SELECT_TOPUP = """
            SELECT id, status, amount_paise, failure_reason, created_at, completed_at, refund_status
              FROM transactions WHERE id = ? AND type = 'TOPUP'""";

    private Optional<TopUpResponse> load(long id) {
        return jdbc.query(SELECT_TOPUP, TopUpService::map, id).stream().findFirst();
    }

    private static TopUpResponse map(ResultSet rs, int rowNum) throws SQLException {
        OffsetDateTime completed = rs.getObject("completed_at", OffsetDateTime.class);
        return new TopUpResponse(rs.getLong("id"), rs.getString("status"), rs.getLong("amount_paise"),
                rs.getString("failure_reason"), rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                completed == null ? null : completed.toInstant(), rs.getString("refund_status"));
    }

    private void setLockTimeout() {
        jdbc.execute("SET LOCAL lock_timeout = '" + lockProps.lockTimeout().toMillis() + "ms'");
    }

    static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
