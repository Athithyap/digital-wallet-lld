package com.example.wallet.topup;

/** What reconciling one stale PENDING top-up did. Returned so tests and logs can see which branch ran. */
public enum ReconcileResult {
    /** Gateway says CAPTURED: PENDING → SUCCESS, wallet credited (the callback was lost or failed). */
    CREDITED,
    /** Gateway says DECLINED: PENDING → FAILED (DECLINED). */
    DECLINED,
    /** Gateway never received the charge: PENDING → FAILED (TIMED_OUT). No money was taken. */
    TIMED_OUT,
    /** Gateway says CAPTURED but crediting failed for a non-transient reason: PENDING → FAILED (CREDIT_FAILED), refund recorded as owed. */
    CREDIT_FAILED_REFUND_REQUESTED,
    /** Someone (usually a late callback) finished it first. Nothing changed. */
    ALREADY_FINISHED,
    /** Gateway still PROCESSING, or a transient DB error: left PENDING, next sweep tries again. */
    STILL_PENDING,
    /** Gateway's amount differs from ours: left PENDING, needs a human. */
    NEEDS_REVIEW
}
