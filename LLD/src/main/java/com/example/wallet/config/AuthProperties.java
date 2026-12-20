package com.example.wallet.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Login lockout policy ({@code wallet.auth.*}). */
@ConfigurationProperties("wallet.auth")
public record AuthProperties(int maxFailedAttempts, Duration lockoutDuration) {

    public AuthProperties {
        if (maxFailedAttempts < 1) {
            throw new IllegalStateException("wallet.auth.max-failed-attempts must be at least 1");
        }
        if (lockoutDuration == null || lockoutDuration.isNegative() || lockoutDuration.isZero()) {
            throw new IllegalStateException("wallet.auth.lockout-duration must be positive");
        }
    }
}
