package com.example.wallet.transfer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * SHA-256 of what the client asked for, stored next to the idempotency key.
 * Same key + same hash = a retry (replay it). Same key + different hash = a different request
 * reusing the key (reject it). Built from the request AS SENT (phone, not wallet id), so it can be
 * compared before we look anything up. "TRANSFER|" keeps a top-up with the same key from matching.
 */
public final class RequestHash {

    private RequestHash() {
    }

    public static String transfer(String toPhone, long amountPaise) {
        return sha256Hex("TRANSFER|" + toPhone + "|" + amountPaise);
    }

    /** Different prefix: a transfer key reused for a top-up never matches, so it gets 422. */
    public static String topUp(long amountPaise) {
        return sha256Hex("TOPUP|" + amountPaise);
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available in the JDK", e);
        }
    }
}
