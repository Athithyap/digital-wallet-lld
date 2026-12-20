package com.example.wallet.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class JwtPropertiesTest {

    private static final Duration TTL = Duration.ofMinutes(15);

    @Test
    void missingSecretFailsStartup() {
        assertThatThrownBy(() -> new JwtProperties(null, "wallet", TTL))
                .hasMessageContaining("WALLET_JWT_SECRET");
    }

    @Test
    void unresolvedEnvPlaceholderFailsStartup() {
        // What Spring passes through when WALLET_JWT_SECRET isn't set at all.
        assertThatThrownBy(() -> new JwtProperties("${WALLET_JWT_SECRET}", "wallet", TTL))
                .hasMessageContaining("at least 32 bytes");
    }

    @Test
    void shortSecretFailsWithoutLeakingIt() {
        assertThatThrownBy(() -> new JwtProperties("short-secret", "wallet", TTL))
                .hasMessageNotContaining("short-secret");
    }

    @Test
    void thirtyTwoByteSecretIsAccepted() {
        assertThatCode(() -> new JwtProperties("x".repeat(32), "wallet", TTL)).doesNotThrowAnyException();
    }
}
