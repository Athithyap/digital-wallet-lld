package com.example.wallet.auth;

import org.springframework.security.oauth2.jwt.Jwt;

/** The token's "sub" claim is the user id. We trust it only because the signature was verified. */
public final class CurrentUser {

    private CurrentUser() {
    }

    public static long id(Jwt jwt) {
        return Long.parseLong(jwt.getSubject());
    }
}
