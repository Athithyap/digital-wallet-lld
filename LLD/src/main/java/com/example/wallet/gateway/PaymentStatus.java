package com.example.wallet.gateway;

/**
 * What the gateway's own records say about one payment (our transaction id = their order id).
 * This is the source of truth for money that came from outside: we ask for it when a callback
 * never arrived, instead of guessing.
 */
public record PaymentStatus(State state, long amountPaise) {

    public enum State {
        /** The gateway never received a charge with this id. No money was taken. */
        NOT_FOUND,
        /** Received, but not decided yet (e.g. the user is still on the bank's OTP page). */
        PROCESSING,
        /** Money taken from the card/UPI account. */
        CAPTURED,
        /** Refused; no money taken. */
        DECLINED
    }

    public static PaymentStatus notFound() {
        return new PaymentStatus(State.NOT_FOUND, 0);
    }
}
