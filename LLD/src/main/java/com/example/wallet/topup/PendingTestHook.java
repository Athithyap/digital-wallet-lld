package com.example.wallet.topup;

/** Test seam to freeze one side of the callback-vs-reconcile race at the dangerous moment. No-op in production. */
public interface PendingTestHook {

    PendingTestHook NONE = new PendingTestHook() {
    };

    /** Callback (or reconcile) won PENDING → SUCCESS (row locked, not committed), wallet not credited yet. */
    default void afterCaptureClaimed(long transactionId) {
    }

    /** Reconcile won PENDING → FAILED (TIMED_OUT) (row locked, not committed). */
    default void afterTimeoutClaimed(long transactionId) {
    }
}
