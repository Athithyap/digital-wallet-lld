package com.example.wallet.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param maxAmountPaise largest single top-up accepted (₹1,00,000 = 10,000,000 paise, set by the product owner)
 * @param pendingTimeout how long a top-up waits for its callback before reconciliation asks the gateway
 */
@ConfigurationProperties("wallet.topup")
public record TopUpProperties(long maxAmountPaise, Duration pendingTimeout, Sweeper sweeper) {

    public record Sweeper(boolean enabled, Duration interval) {
    }

    public TopUpProperties {
        if (maxAmountPaise <= 0) {
            throw new IllegalStateException("wallet.topup.max-amount-paise must be positive");
        }
        if (pendingTimeout == null || pendingTimeout.isNegative() || pendingTimeout.isZero()) {
            throw new IllegalStateException("wallet.topup.pending-timeout must be positive");
        }
    }
}
