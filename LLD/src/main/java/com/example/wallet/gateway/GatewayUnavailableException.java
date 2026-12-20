package com.example.wallet.gateway;

/**
 * The charge request definitely didn't reach the gateway (e.g. connection refused), so it is safe
 * to mark the top-up FAILED. A TIMEOUT is different: the gateway may have charged the user, so we
 * must NOT treat it as this. We leave the top-up PENDING and let the callback or the sweeper decide.
 */
public class GatewayUnavailableException extends RuntimeException {

    public GatewayUnavailableException(String message) {
        super(message);
    }
}
