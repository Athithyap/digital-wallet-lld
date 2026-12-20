package com.example.wallet.topup;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record TopUpRequest(@NotNull @Positive Long amountPaise) {
}
