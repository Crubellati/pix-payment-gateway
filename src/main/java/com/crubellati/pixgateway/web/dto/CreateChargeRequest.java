package com.crubellati.pixgateway.web.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record CreateChargeRequest(
        @NotNull @Positive @Max(100_000_000L) Long amountCents,
        @Size(max = 140) String description,
        @Min(60) @Max(86400) Integer expiresInSeconds
) {
}
