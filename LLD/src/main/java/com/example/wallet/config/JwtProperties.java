package com.example.wallet.config;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * JWT settings ({@code wallet.jwt.*}). The secret comes only from WALLET_JWT_SECRET.
 * The app refuses to start with a missing or short secret instead of signing tokens with a weak key.
 */
@ConfigurationProperties("wallet.jwt")
public record JwtProperties(String secret, String issuer, Duration ttl) {

    /** HS256 needs a key of at least 256 bits = 32 bytes. */
    public static final int MIN_SECRET_BYTES = 32;

    public JwtProperties {
        // An unset env var arrives as the literal text "${WALLET_JWT_SECRET}" (21 bytes), so it fails here too.
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            // Never put the secret itself in the message.
            throw new IllegalStateException(
                    "WALLET_JWT_SECRET must be set and at least " + MIN_SECRET_BYTES + " bytes long");
        }
        if (issuer == null || issuer.isBlank()) {
            throw new IllegalStateException("wallet.jwt.issuer must be set");
        }
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalStateException("wallet.jwt.ttl must be positive");
        }
    }
}
