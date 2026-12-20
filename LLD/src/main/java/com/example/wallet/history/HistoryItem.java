package com.example.wallet.history;

import java.time.Instant;

/**
 * One line of history. Deliberately has no phone, email, PAN, user id or wallet id of the
 * other person. {@code amountPaise} is always positive; {@code direction} says which way.
 */
public record HistoryItem(
        long transactionId,
        String type,              // TRANSFER, TOPUP, SEED
        String direction,         // DEBIT (money out) or CREDIT (money in)
        long amountPaise,
        long balanceAfterPaise,
        String counterpartyName,  // "Ravi K." for transfers, null for top-ups / opening balance
        Instant createdAt) {
}
