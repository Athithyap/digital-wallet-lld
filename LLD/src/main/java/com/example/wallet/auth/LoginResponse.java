package com.example.wallet.auth;

public record LoginResponse(String accessToken, String tokenType, long expiresInSeconds) {
}
