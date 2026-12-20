package com.example.wallet.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code wallet.transfer.*}. lockTimeout: how long a transfer may wait for a wallet row lock. */
@ConfigurationProperties("wallet.transfer")
public record TransferProperties(Duration lockTimeout) {

    public TransferProperties {
        if (lockTimeout == null || lockTimeout.isNegative() || lockTimeout.isZero()) {
            throw new IllegalStateException("wallet.transfer.lock-timeout must be positive");
        }
    }
}
