package com.example.wallet.gateway;

/** Implemented by the top-up module. In production this would be an HTTP webhook (see DESIGN.md D31). */
public interface GatewayCallbacks {

    void onPaymentResult(long transactionId, long amountPaise, GatewayOutcome outcome);
}
