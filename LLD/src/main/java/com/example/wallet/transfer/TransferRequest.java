package com.example.wallet.transfer;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/** amountPaise is a Long (not long) so a missing value is "null → rejected", not "0". */
public record TransferRequest(
        @NotBlank @Pattern(regexp = "\\d{10}", message = "must be 10 digits") String toPhone,
        @NotNull @Positive Long amountPaise) {
}
