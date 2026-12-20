package com.example.wallet.error;

import org.springframework.http.HttpStatus;

/** Same response for unknown phone and wrong PIN. */
public class InvalidCredentialsException extends ApiException {

    public InvalidCredentialsException() {
        super(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Phone number or PIN is incorrect");
    }
}
