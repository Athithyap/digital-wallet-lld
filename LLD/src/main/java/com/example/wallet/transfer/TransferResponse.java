package com.example.wallet.transfer;

import java.time.Instant;

/**
 * {@code toName} is the short display name ("Ravi K."); the receiver's phone is never echoed back.
 * {@code balanceAfterPaise} is null for a FAILED transfer (the client gets a 422 instead).
 * Every field comes from stored rows, so a replay builds exactly the same body as the original.
 */
public record TransferResponse(
        long transactionId,
        String status,
        long amountPaise,
        String toName,
        Long balanceAfterPaise,
        Instant createdAt) {
}
