package com.example.wallet.transfer;

/**
 * Test seam with checkpoints inside a transfer. A test can register a bean that blocks at one
 * of them to hold two requests at exactly that point and force a specific interleaving.
 * There is no production bean: the service falls back to {@link #NONE}, which does nothing.
 */
public interface TransferTestHook {

    TransferTestHook NONE = new TransferTestHook() { };

    /** After this request's idempotency key is claimed (row inserted, not yet committed). */
    default void afterKeyClaimed() {
    }

    /** After the first wallet row is locked, before the second. */
    default void afterFirstLock() {
    }

    /** After the balance check passed, before any balance is written. */
    default void betweenCheckAndWrite() {
    }
}
