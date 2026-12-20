package com.example.wallet.gateway;

/**
 * A card/UPI gateway. charge() only STARTS a payment; the result arrives later through
 * GatewayCallbacks.onPaymentResult. It may arrive once, twice, late, or never.
 * Our transaction id is passed as the merchant order id, so the gateway dedupes by it too.
 */
public interface PaymentGateway {

    /** @throws GatewayUnavailableException if the request definitely did not reach the gateway */
    void charge(long transactionId, long amountPaise);

    /**
     * Give the money back for a payment we refused to credit (captured after we failed it, or uncreditable).
     * Idempotent by transactionId (sent as the refund's idempotency key): calling it again for the same
     * payment refunds nothing more. That is what makes retrying it safe.
     *
     * @throws GatewayUnavailableException or any RuntimeException if the outcome is unknown; the caller retries
     */
    void refund(long transactionId, long amountPaise);

    /**
     * Ask the gateway what happened to a payment. Read-only, so it is safe to call any number of times.
     * Used by reconciliation when no callback arrived in time.
     *
     * @throws GatewayUnavailableException if the gateway can't be reached; the answer is unknown, try later
     */
    PaymentStatus status(long transactionId);
}
