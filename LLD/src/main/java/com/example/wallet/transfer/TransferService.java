package com.example.wallet.transfer;

import com.example.wallet.config.TransferProperties;
import com.example.wallet.error.AccountNotAllowedException;
import com.example.wallet.error.BadRequestException;
import com.example.wallet.error.ConflictException;
import com.example.wallet.error.NotFoundException;
import com.example.wallet.error.UnprocessableException;
import com.example.wallet.notification.TransferCompleted;
import com.example.wallet.user.AccountPolicy;
import com.example.wallet.user.DisplayNames;
import com.example.wallet.user.User;
import com.example.wallet.user.UserRepository;
import com.example.wallet.wallet.Wallet;
import com.example.wallet.wallet.WalletRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Idempotent peer-to-peer transfer.
 *
 * <pre>
 *   1. Seen this (user, key) before?            → replay it (or 422 if the request differs)
 *   2. Validate receiver / self / KYC           → 4xx, nothing stored, key NOT used up
 *   3. Claim the key: INSERT … ON CONFLICT DO NOTHING
 *        lost the race to an identical request → replay the winner's result
 *   4. Lock both wallets (lowest id first), check balance, move money, write ledger
 *   5. Mark the claimed row SUCCESS / FAILED    → all of 3–5 commit together, or none of it does
 *   6. On SUCCESS, publish TransferCompleted    → notifications sent after commit, asynchronously
 * </pre>
 */
@Service
public class TransferService {

    static final String INSUFFICIENT_FUNDS = "INSUFFICIENT_FUNDS";

    private final UserRepository users;
    private final WalletRepository wallets;
    private final WalletTransactionRepository transactions;
    private final LedgerEntryRepository ledger;
    private final JdbcTemplate jdbc;
    private final TransferProperties props;
    private final Clock clock;
    private final ApplicationEventPublisher events;
    private final TransferTestHook testHook;

    TransferService(UserRepository users, WalletRepository wallets, WalletTransactionRepository transactions,
                    LedgerEntryRepository ledger, JdbcTemplate jdbc, TransferProperties props, Clock clock,
                    ApplicationEventPublisher events, ObjectProvider<TransferTestHook> testHook) {
        this.events = events;
        this.users = users;
        this.wallets = wallets;
        this.transactions = transactions;
        this.ledger = ledger;
        this.jdbc = jdbc;
        this.props = props;
        this.clock = clock;
        this.testHook = testHook.getIfAvailable(() -> TransferTestHook.NONE);
    }

    @Transactional
    public TransferResult send(long senderUserId, String toPhone, long amountPaise, String idempotencyKey) {
        if (amountPaise <= 0) {
            throw new BadRequestException("INVALID_AMOUNT", "amountPaise must be greater than 0");
        }
        setLockTimeout(); // covers waiting on another request's key (step 3) and on wallet rows (step 4)
        String requestHash = RequestHash.transfer(toPhone, amountPaise);

        // ---- 1. Retry of something we already finished? Replay it. ----
        // Done BEFORE the business checks on purpose: if the receiver was deactivated after the
        // money moved, the retry must still say "SUCCESS", not 403.
        Optional<WalletTransaction> previous =
                transactions.findByInitiatedByAndIdempotencyKey(senderUserId, idempotencyKey);
        if (previous.isPresent()) {
            return replay(previous.get(), requestHash);
        }

        // ---- 2. Validate. Failures here store nothing, so the key can be used again. ----
        User sender = users.findById(senderUserId).orElseThrow(AccountNotAllowedException::inactive);
        User receiver = users.findByPhone(toPhone)
                .orElseThrow(() -> new NotFoundException("RECEIVER_NOT_FOUND", "No wallet user has this phone number"));
        if (receiver.getId().equals(sender.getId())) {
            throw new BadRequestException("SELF_TRANSFER", "You can't send money to yourself");
        }
        AccountPolicy.requireCanSendMoney(sender);
        if (!receiver.isActive()) {
            throw AccountNotAllowedException.receiverNotAllowed();
        }
        long fromId = wallets.findIdByUserId(sender.getId()).orElseThrow(() -> noWallet(sender));
        long toId = wallets.findIdByUserId(receiver.getId()).orElseThrow(() -> noWallet(receiver));
        Instant now = clock.instant();

        // ---- 3. Claim the key ----
        Optional<Long> claimed = claimKey(fromId, toId, amountPaise, senderUserId, idempotencyKey, requestHash, now);
        if (claimed.isEmpty()) {
            // An identical request claimed it first. Postgres made our INSERT wait until that
            // request COMMITTED, so its finished row is now visible: replay it.
            WalletTransaction winner = transactions.findByInitiatedByAndIdempotencyKey(senderUserId, idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("Key conflict but no row found"));
            return replay(winner, requestHash);
        }
        testHook.afterKeyClaimed();
        WalletTransaction txn = transactions.findById(claimed.get()).orElseThrow();

        // ---- 4. Lock both wallet rows, lowest id first (no deadlocks), then check ----
        Wallet first = wallets.lockById(Math.min(fromId, toId)).orElseThrow();
        testHook.afterFirstLock();
        Wallet second = wallets.lockById(Math.max(fromId, toId)).orElseThrow();
        Wallet from = first.getId() == fromId ? first : second;
        Wallet to = from == first ? second : first;

        if (from.getBalancePaise() < amountPaise) {
            txn.markFailed(INSUFFICIENT_FUNDS, now);
            return new TransferResult(response(txn, receiver.getName(), null), false);
        }

        testHook.betweenCheckAndWrite();

        // ---- 5. Move the money, write the ledger, complete the claimed row ----
        from.debit(amountPaise, now);
        to.credit(amountPaise, now);
        ledger.save(new LedgerEntry(txn.getId(), fromId, -amountPaise, from.getBalancePaise(), now));
        ledger.save(new LedgerEntry(txn.getId(), toId, amountPaise, to.getBalancePaise(), now));
        txn.markSucceeded(now);

        // ---- 6. Queue the notification. Delivered only after COMMIT, on another thread. ----
        // Not published for FAILED transfers or for replays (a retry must not notify twice).
        events.publishEvent(new TransferCompleted(txn.getId(), sender.getId(), receiver.getId(), amountPaise,
                DisplayNames.shortName(sender.getName()), DisplayNames.shortName(receiver.getName())));
        return new TransferResult(response(txn, receiver.getName(), from.getBalancePaise()), false);
    }

    /**
     * INSERT the PENDING row unless (initiated_by, idempotency_key) already exists.
     *
     * Why not "SELECT, and INSERT if missing"? Two identical requests would both see "missing"
     * and both go on to move money. ON CONFLICT is atomic: if another uncommitted transaction
     * already inserted this key, Postgres makes us WAIT for it. If it commits, we insert nothing
     * (empty result). If it rolls back, our insert goes ahead. Unlike a plain INSERT hitting the
     * unique constraint, this doesn't raise an error that would abort our whole transaction.
     *
     * The PENDING row is never visible to anyone else: it is completed before this transaction commits.
     */
    private Optional<Long> claimKey(long fromId, long toId, long amountPaise, long userId,
                                    String key, String requestHash, Instant now) {
        List<Long> ids = jdbc.queryForList("""
                INSERT INTO transactions (type, status, from_wallet_id, to_wallet_id, amount_paise,
                                          initiated_by, idempotency_key, request_hash, created_at)
                VALUES ('TRANSFER', 'PENDING', ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (initiated_by, idempotency_key) DO NOTHING
                RETURNING id""", Long.class,
                fromId, toId, amountPaise, userId, key, requestHash, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        return ids.stream().findFirst();
    }

    /** Rebuild the original response purely from stored rows, so it is byte-for-byte the same. */
    private TransferResult replay(WalletTransaction previous, String requestHash) {
        if (!previous.getRequestHash().equals(requestHash)) {
            throw new UnprocessableException("IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used for a different request. Use a new key.");
        }
        if (previous.getStatus() == TransactionStatus.PENDING) {
            // Can't happen for transfers today (PENDING is never committed). Kept for safety.
            throw new ConflictException("REQUEST_IN_PROGRESS", "This request is still being processed");
        }
        String receiverName = wallets.findById(previous.getToWalletId())
                .flatMap(w -> users.findById(w.getUserId()))
                .map(User::getName)
                .orElse(null);
        Long balanceAfter = previous.getStatus() == TransactionStatus.SUCCESS
                ? ledger.findByTransactionIdAndWalletId(previous.getId(), previous.getFromWalletId())
                        .map(LedgerEntry::getBalanceAfterPaise).orElseThrow()
                : null;
        return new TransferResult(response(previous, receiverName, balanceAfter), true);
    }

    /**
     * SET LOCAL lasts until this transaction ends. If a lock isn't granted in time, Postgres
     * raises 55P03 → Spring ConcurrencyFailureException → 503 TRY_AGAIN. The value is a whole
     * number of ms, so building the SQL string is safe.
     */
    private void setLockTimeout() {
        jdbc.execute("SET LOCAL lock_timeout = '" + props.lockTimeout().toMillis() + "ms'");
    }

    private static TransferResponse response(WalletTransaction txn, String receiverName, Long senderBalanceAfter) {
        return new TransferResponse(txn.getId(), txn.getStatus().name(), txn.getAmountPaise(),
                DisplayNames.shortName(receiverName), senderBalanceAfter, txn.getCreatedAt());
    }

    private static IllegalStateException noWallet(User user) {
        return new IllegalStateException("User " + user.getId() + " has no wallet");
    }
}
