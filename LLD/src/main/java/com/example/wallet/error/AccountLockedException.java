package com.example.wallet.error;

import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

public class AccountLockedException extends ApiException {

    public AccountLockedException(Duration retryAfter) {
        super(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS", "Too many wrong PINs. Try again later.",
                Map.of(), Map.of(HttpHeaders.RETRY_AFTER, String.valueOf(roundUpSeconds(retryAfter))));
    }

    /** Round up so the client never retries a second too early. */
    private static long roundUpSeconds(Duration d) {
        return Math.max(1, (d.toMillis() + 999) / 1000);
    }

    public long retryAfterSeconds() {
        return Long.parseLong(headers().get(HttpHeaders.RETRY_AFTER));
    }
}
