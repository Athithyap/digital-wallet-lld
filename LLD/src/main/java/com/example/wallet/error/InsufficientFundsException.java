package com.example.wallet.error;

import java.util.Map;
import org.springframework.http.HttpStatus;

/** Thrown AFTER the FAILED transaction row has been committed, so the client gets its id. */
public class InsufficientFundsException extends ApiException {

    public InsufficientFundsException(long transactionId, boolean replayed) {
        super(HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_FUNDS", "Not enough balance for this transfer",
                Map.of("transactionId", transactionId),
                replayed ? Map.of(IdempotencyHeaders.REPLAYED, "true") : Map.of());
    }
}
