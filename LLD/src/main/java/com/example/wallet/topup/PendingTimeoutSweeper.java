package com.example.wallet.topup;

import com.example.wallet.config.TopUpProperties;
import com.example.wallet.gateway.GatewayUnavailableException;
import com.example.wallet.retry.TransientRetry;
import java.time.Clock;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every {@code wallet.topup.sweeper.interval}, reconciles top-ups that have been PENDING for longer than
 * {@code wallet.topup.pending-timeout} (60s, from the original notes): it asks the gateway what really
 * happened to each one ({@link TopUpService#reconcile}) instead of failing it blindly.
 *
 * Why not just mark them FAILED (the first version did)? Because "no callback" does not mean "no money".
 * A lost webhook, or a callback that crashed while crediting, leaves a payment the gateway CAPTURED.
 * Failing it would tell the user "failed" while their bank shows the debit, and nobody would refund it.
 *
 * Two phases, because the gateway must never be called inside a DB transaction:
 * <ol>
 *   <li>A short transaction picks candidate ids with {@code FOR UPDATE SKIP LOCKED}: a row a callback is
 *       completing right now is locked, so we skip it (it's about to stop being PENDING). The locks are
 *       released as soon as this transaction commits.</li>
 *   <li>For each id, outside any transaction: ask the gateway, then apply the answer with the usual
 *       compare-and-set. If a callback beats us in between, our CAS updates 0 rows and we do nothing.</li>
 * </ol>
 * Several app instances can run this at once: at worst two of them ask the gateway about the same row,
 * which is read-only, and the CAS lets only one of them act.
 */
@Component
public class PendingTimeoutSweeper implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(PendingTimeoutSweeper.class);
    static final int BATCH_SIZE = 500;   // bounds one round's work; not tuned

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransientRetry retry;
    private final TopUpService topUps;
    private final TopUpProperties props;
    private final Clock clock;

    PendingTimeoutSweeper(JdbcTemplate jdbc, TransactionTemplate tx, TransientRetry retry, TopUpService topUps,
                          TopUpProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.retry = retry;
        this.topUps = topUps;
        this.props = props;
        this.clock = clock;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        if (props.sweeper().enabled()) {
            registrar.addFixedDelayTask(this::sweepSafely, props.sweeper().interval());
        }
    }

    private void sweepSafely() {
        try {
            int resolved = sweepOnce();
            if (resolved > 0) {
                log.info("Reconciled {} stale top-up(s)", resolved);
            }
        } catch (RuntimeException e) {
            log.warn("Reconcile sweep failed, will try next round: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * One batch. Returns how many rows this round moved out of PENDING. Public so tests can run it at
     * exact moments.
     */
    public int sweepOnce() {
        List<Long> ids = staleIds();
        int resolved = 0;
        for (int i = 0; i < ids.size(); i++) {
            long id = ids.get(i);
            try {
                ReconcileResult r = topUps.reconcile(id);
                if (r != ReconcileResult.STILL_PENDING && r != ReconcileResult.NEEDS_REVIEW
                        && r != ReconcileResult.ALREADY_FINISHED) {
                    resolved++;
                }
            } catch (GatewayUnavailableException e) {
                // The gateway is down: asking about the other rows now would only fail the same way.
                log.warn("Gateway unreachable during reconcile; {} row(s) left for next round", ids.size() - i);
                break;
            } catch (RuntimeException e) {
                // One bad row must not stop the others.
                log.warn("Reconcile failed transactionId={} error={}", id, e.getClass().getSimpleName());
            }
        }
        return resolved;
    }

    private List<Long> staleIds() {
        return retry.run(() -> tx.execute(s -> jdbc.queryForList("""
                SELECT id FROM transactions
                 WHERE status = 'PENDING' AND type = 'TOPUP' AND created_at < ?
                 ORDER BY created_at
                 LIMIT ?
                   FOR UPDATE SKIP LOCKED""", Long.class,
                TopUpService.utc(clock.instant().minus(props.pendingTimeout())), BATCH_SIZE)));
    }
}
