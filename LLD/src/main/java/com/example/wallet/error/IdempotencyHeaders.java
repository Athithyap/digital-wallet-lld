package com.example.wallet.error;

import java.util.regex.Pattern;

public final class IdempotencyHeaders {

    /** Request header the client sends. */
    public static final String KEY = "Idempotency-Key";
    /** Response header we add when the response is a replay of an earlier one. */
    public static final String REPLAYED = "Idempotent-Replayed";

    private static final Pattern VALID_KEY = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private IdempotencyHeaders() {
    }

    /** Every money-moving endpoint calls this. Returns the key, or throws 400 IDEMPOTENCY_KEY_REQUIRED. */
    public static String requireValid(String key) {
        if (key == null || !VALID_KEY.matcher(key).matches()) {
            throw new BadRequestException("IDEMPOTENCY_KEY_REQUIRED",
                    "Send an Idempotency-Key header: 1-64 letters, digits, '-' or '_' (a UUID is ideal)");
        }
        return key;
    }
}
