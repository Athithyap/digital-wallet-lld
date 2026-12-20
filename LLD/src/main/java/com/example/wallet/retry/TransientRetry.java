package com.example.wallet.retry;

import com.example.wallet.config.RetryProperties;
import com.example.wallet.error.ApiException;
import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Re-runs a unit of work when the DATABASE aborted it for a reason that says nothing about the
 * request itself, so trying again can succeed:
 * <ul>
 *   <li>40P01 deadlock_detected: Postgres killed us to break a lock cycle.</li>
 *   <li>40001 serialization_failure.</li>
 * </ul>
 * Never retried:
 * <ul>
 *   <li>Business outcomes (ApiException, or a FAILED result such as insufficient funds): the
 *       answer won't change, and retrying a money decision is how double-spends happen.</li>
 *   <li>55P03 lock timeout: we already waited lock-timeout; the client gets 503 and decides.</li>
 *   <li>Constraint violations and everything else: a bug, not bad luck.</li>
 * </ul>
 *
 * MUST wrap the whole DB transaction from OUTSIDE (call it around a @Transactional method or a
 * TransactionTemplate). After a deadlock Postgres has aborted the transaction, so retrying a
 * statement inside it fails with "current transaction is aborted". Each attempt needs a fresh one.
 * Safe for money because every money-moving unit is idempotent: a retry re-checks the key first.
 */
@Component
public class TransientRetry {

    private static final Logger log = LoggerFactory.getLogger(TransientRetry.class);
    private static final Set<String> RETRYABLE_SQL_STATES = Set.of("40P01", "40001");

    private final RetryProperties props;

    public TransientRetry(RetryProperties props) {
        this.props = props;
    }

    public <T> T run(Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return work.get();
            } catch (RuntimeException e) {
                if (!isRetryable(e) || attempt >= props.maxAttempts()) {
                    throw e;
                }
                log.warn("Transient DB error sqlState={} attempt={}/{}; retrying",
                        sqlState(e).orElse("?"), attempt, props.maxAttempts());
                pause(attempt, e);
            }
        }
    }

    public static boolean isRetryable(Throwable e) {
        if (e instanceof ApiException) {
            return false;
        }
        return sqlState(e).filter(RETRYABLE_SQL_STATES::contains).isPresent();
    }

    static Optional<String> sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return Optional.of(sql.getSQLState());
            }
        }
        return Optional.empty();
    }

    /** Back off a bit longer each time, with jitter so two retrying requests don't collide again in lockstep. */
    private void pause(int attempt, RuntimeException original) {
        long base = props.backoff().toMillis();
        try {
            Thread.sleep(base * attempt + ThreadLocalRandom.current().nextLong(base + 1));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw original;
        }
    }
}
