package com.example.wallet.topup;

/** What a gateway callback did. Returned so tests (and logs) can see which branch ran. */
public enum CallbackResult {
    /** PENDING → SUCCESS, wallet credited. */
    CREDITED,
    /** PENDING → FAILED (DECLINED). */
    MARKED_FAILED,
    /** Duplicate callback: the row was already finished the same way. Nothing changed. */
    ALREADY_FINISHED,
    /** CAPTURED arrived after the row became FAILED (usually TIMED_OUT). No credit; refund recorded as owed (RefundService pays it). */
    LATE_CAPTURE_REFUND_REQUESTED,
    /** The callback's amount doesn't match ours. Nothing changed; needs a human. */
    AMOUNT_MISMATCH,
    /** No top-up with this id. */
    UNKNOWN_TRANSACTION
}
