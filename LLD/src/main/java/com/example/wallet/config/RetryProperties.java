package com.example.wallet.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("wallet.retry")
public record RetryProperties(int maxAttempts, Duration backoff) {

    public RetryProperties {
        if (maxAttempts < 1) {
            throw new IllegalStateException("wallet.retry.max-attempts must be at least 1");
        }
        if (backoff == null || backoff.isNegative()) {
            throw new IllegalStateException("wallet.retry.backoff must not be negative");
        }
    }
}
