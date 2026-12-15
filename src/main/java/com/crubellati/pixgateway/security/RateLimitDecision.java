package com.crubellati.pixgateway.security;

public record RateLimitDecision(boolean allowed, int limit, int remaining, long retryAfterSeconds) {
}
