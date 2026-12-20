package com.example.wallet.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record LoginRequest(
        @NotBlank @Pattern(regexp = "\\d{10}", message = "must be 10 digits") String phone,
        @NotBlank @Pattern(regexp = "\\d{6}", message = "must be 6 digits") String pin) {

    /** Records print every field by default — keep the PIN out of logs. */
    @Override
    public String toString() {
        return "LoginRequest[phone=" + phone + ", pin=******]";
    }
}
