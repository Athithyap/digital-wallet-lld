package com.example.wallet.notification;

/**
 * Published inside the transfer's DB transaction; delivered only AFTER it commits.
 * Names are already the short display form ("Ravi K."). No phone numbers.
 */
public record TransferCompleted(
        long transactionId,
        long senderUserId,
        long receiverUserId,
        long amountPaise,
        String senderName,
        String receiverName) {
}
