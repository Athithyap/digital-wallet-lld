package com.example.wallet.topup;

import com.example.wallet.config.RefundProperties;
import com.example.wallet.gateway.PaymentGateway;
import com.example.wallet.retry.TransientRetry;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Refunds that survive crashes and gateway outages: the "outbox" idea applied to one column set.
 *
 * <pre>
 *   tx: CAS row → FAILED  +  refund_status = PENDING   ── COMMIT     (the debt is now on disk)
 *   after commit: attemptNow(id)  ── claim ── gateway.refund() ── DONE
 *                                              └ fails/crash → stays PENDING
 *   every 10s: retryDueOnce() ── claim due rows ── gateway.refund() ── DONE | back off | MANUAL
 * </pre>
 *
 * Why it can't lose a refund: the request is written in the SAME transaction as the FAILED status, so
 * there is no moment where the user is told "failed" and no refund is recorded as owed.
 *
 * Why it can't refund twice (by our own doing):
 * <ul>
 *   <li>Requesting is a compare-and-set ({@code AND refund_status IS NULL}): a duplicate late callback
 *       requests nothing.</li>
 *   <li>Claiming a row pushes {@code refund_next_attempt_at} forward by a lease, in one UPDATE; a second
 *       worker's claim sees it isn't due and gets 0 rows.</li>
 *   <li>If a lease expires mid-call (very slow gateway) two calls CAN happen. That is why the gateway
 *       refund is idempotent by our transaction id: the second call is a no-op on their side.</li>
 * </ul>
 * At-least-once delivery + an idempotent receiver = effectively once.
 */
@Service
public class RefundService implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);
    static final int BATCH_SIZE = 100;   // bounds one round's work; not tuned

    private record Claim(long id, long amountPaise, int attempt) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransientRetry retry;
    private final PaymentGateway gateway;
    private final RefundProperties props;
    private final Clock clock;

    RefundService(JdbcTemplate jdbc, TransactionTemplate tx, TransientRetry retry, PaymentGateway gateway,
                  RefundProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.retry = retry;
        this.gateway = gateway;
        this.props = props;
        this.clock = clock;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        if (props.enabled()) {
            registrar.addFixedDelayTask(this::retrySafely, props.interval());
        }
    }

    // =====================================================================================
    // 1. Record the debt (inside the caller's transaction)
    // =====================================================================================

    /**
     * Records that this FAILED top-up owes the user a refund. MUST run in the same transaction that made
     * it FAILED, so the two commit together or not at all.
     *
     * @return true if this call created the request; false if one already existed (duplicate callback)
     */
    boolean requestInCurrentTx(long id, Instant now) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("A refund must be requested in the transaction that fails the top-up");
        }
        return jdbc.update("""
                UPDATE transactions
                   SET refund_status = 'PENDING', refund_requested_at = ?, refund_next_attempt_at = ?
                 WHERE id = ? AND type = 'TOPUP' AND status = 'FAILED' AND refund_status IS NULL""",
                TopUpService.utc(now), TopUpService.utc(now), id) == 1;
    }

    // =====================================================================================
    // 2. Pay it back
    // =====================================================================================

    /** Fast path, right after the requesting transaction committed. Never throws: the retrier is the safety net. */
    void attemptNow(long id) {
        try {
            List<Claim> claimed = claim(id);
            claimed.forEach(this::attempt);
        } catch (RuntimeException e) {
            log.warn("Refund fast path failed, retrier will pick it up transactionId={} error={}",
                    id, e.getClass().getSimpleName());
        }
    }

    /** One batch of due refunds. Returns how many were confirmed DONE. Public so tests can run it at exact moments. */
    public int retryDueOnce() {
        int done = 0;
        for (Claim c : claim(null)) {
            done += attempt(c) ? 1 : 0;
        }
        return done;
    }

    private void retrySafely() {
        try {
            int done = retryDueOnce();
            if (done > 0) {
                log.info("Retried refunds, {} confirmed", done);
            }
        } catch (RuntimeException e) {
            log.warn("Refund retry round failed, will try next round: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * Claims due refunds in one short transaction: counts the attempt and hides the row for a lease.
     * {@code SKIP LOCKED} so two workers never wait on each other; the second one just gets other rows.
     *
     * @param onlyId claim just this row (fast path), or null for any due rows (retrier)
     */
    private List<Claim> claim(Long onlyId) {
        Instant now = clock.instant();
        return retry.run(() -> tx.execute(s -> jdbc.query("""
                UPDATE transactions t
                   SET refund_attempts = t.refund_attempts + 1, refund_next_attempt_at = ?
                 WHERE t.refund_status = 'PENDING'
                   AND t.id IN (SELECT id FROM transactions
                                 WHERE refund_status = 'PENDING' AND refund_next_attempt_at <= ?
                                   AND (CAST(? AS BIGINT) IS NULL OR id = ?)
                                 ORDER BY refund_next_attempt_at
                                 LIMIT ?
                                   FOR UPDATE SKIP LOCKED)
                RETURNING t.id, t.amount_paise, t.refund_attempts""",
                (rs, n) -> new Claim(rs.getLong(1), rs.getLong(2), rs.getInt(3)),
                TopUpService.utc(now.plus(props.lease())), TopUpService.utc(now), onlyId, onlyId, BATCH_SIZE)));
    }

    /** Calls the gateway (no transaction open) and records the outcome. Returns true if confirmed DONE. */
    private boolean attempt(Claim c) {
        try {
            gateway.refund(c.id(), c.amountPaise());
        } catch (RuntimeException e) {
            recordFailure(c, e);
            return false;
        }
        retry.run(() -> jdbc.update("""
                UPDATE transactions SET refund_status = 'DONE', refund_completed_at = ?
                 WHERE id = ? AND refund_status = 'PENDING'""", TopUpService.utc(clock.instant()), c.id()));
        log.info("Refund confirmed transactionId={} attempt={}", c.id(), c.attempt());
        return true;
    }

    /**
     * Back off, or give up to a human. {@code AND refund_attempts = ?}: only if nobody claimed the row after
     * us (an expired lease); otherwise we'd shorten their lease.
     */
    private void recordFailure(Claim c, RuntimeException e) {
        if (c.attempt() >= props.maxAttempts()) {
            retry.run(() -> jdbc.update("""
                    UPDATE transactions SET refund_status = 'MANUAL'
                     WHERE id = ? AND refund_status = 'PENDING' AND refund_attempts = ?""", c.id(), c.attempt()));
            log.error("Refund gave up after {} attempts, needs a human transactionId={} error={}",
                    c.attempt(), c.id(), e.getClass().getSimpleName());
            return;
        }
        Instant next = clock.instant().plus(props.backoffAfter(c.attempt()));
        retry.run(() -> jdbc.update("""
                UPDATE transactions SET refund_next_attempt_at = ?
                 WHERE id = ? AND refund_status = 'PENDING' AND refund_attempts = ?""",
                TopUpService.utc(next), c.id(), c.attempt()));
        log.warn("Refund attempt failed transactionId={} attempt={} error={} nextAttemptAt={}",
                c.id(), c.attempt(), e.getClass().getSimpleName(), next);
    }
}
