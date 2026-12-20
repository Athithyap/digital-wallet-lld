package com.example.wallet.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Rates are probabilities (0..1). Whatever is left after capture + decline + unreachable = never calls back. */
@ConfigurationProperties("wallet.gateway.fake")
public record FakeGatewayProperties(double captureRate, double declineRate, double unreachableRate,
                                    Duration minDelay, Duration maxDelay) {

    public FakeGatewayProperties {
        if (captureRate < 0 || declineRate < 0 || unreachableRate < 0
                || captureRate + declineRate + unreachableRate > 1.0) {
            throw new IllegalStateException("wallet.gateway.fake rates must be >= 0 and add up to at most 1");
        }
        if (minDelay == null || maxDelay == null || maxDelay.compareTo(minDelay) < 0) {
            throw new IllegalStateException("wallet.gateway.fake max-delay must be >= min-delay");
        }
    }
}
