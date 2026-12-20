package com.example.wallet.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Durable refund retries. All values are starting defaults, not tuned.
 *
 * @param enabled      run the background retrier (off in tests; they call retryDueOnce())
 * @param interval     how often the retrier looks for due refunds
 * @param lease        how long a claimed refund is hidden from other workers; must exceed a gateway call's timeout
 * @param backoffBase  wait after the 1st failed attempt; doubles each time
 * @param backoffMax   cap on the wait
 * @param maxAttempts  after this many attempts the refund becomes MANUAL (a person must look)
 */
@ConfigurationProperties("wallet.topup.refund")
public record RefundProperties(boolean enabled, Duration interval, Duration lease, Duration backoffBase,
                               Duration backoffMax, int maxAttempts) {

    public RefundProperties {
        if (interval == null || lease == null || backoffBase == null || backoffMax == null
                || interval.isNegative() || interval.isZero() || lease.isNegative() || lease.isZero()
                || backoffBase.isNegative() || backoffBase.isZero() || backoffMax.compareTo(backoffBase) < 0) {
            throw new IllegalStateException("wallet.topup.refund durations must be positive, backoff-max >= backoff-base");
        }
        if (maxAttempts < 1) {
            throw new IllegalStateException("wallet.topup.refund.max-attempts must be >= 1");
        }
    }

    /** Wait before the next attempt after {@code attempts} failed ones: base × 2^(attempts-1), capped. */
    public Duration backoffAfter(int attempts) {
        int doublings = Math.min(Math.max(attempts - 1, 0), 30);   // 2^30 × any sane base is already past the cap
        Duration wait = backoffBase.multipliedBy(1L << doublings);
        return wait.compareTo(backoffMax) > 0 ? backoffMax : wait;
    }
}
