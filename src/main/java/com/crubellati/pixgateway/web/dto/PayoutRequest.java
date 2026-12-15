package com.crubellati.pixgateway.web.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record PayoutRequest(
        @NotNull @Positive @Max(100_000_000L) Long amountCents
) {
}
