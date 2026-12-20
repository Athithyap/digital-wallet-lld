package com.example.wallet.topup;

import java.time.Instant;

/**
 * status: PENDING → SUCCESS | FAILED.
 * failureReason: DECLINED, TIMED_OUT, GATEWAY_UNAVAILABLE, CREDIT_FAILED (null otherwise).
 * refundStatus: null (nothing owed), PENDING (we owe it and are retrying), DONE, MANUAL (support is on it).
 */
public record TopUpResponse(long transactionId, String status, long amountPaise, String failureReason,
                            Instant createdAt, Instant completedAt, String refundStatus) {
}
