package com.crubellati.pixgateway.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record CreateSubscriptionRequest(
        @NotBlank @Size(max = 500) String url,
        List<String> events
) {
}
