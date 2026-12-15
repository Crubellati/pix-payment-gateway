package com.crubellati.pixgateway.security;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/** Fixed-window rate limiter for the local/demo profile (single instance). */
@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "false", matchIfMissing = true)
public class InMemoryRateLimiter implements RateLimiter {

    private record Window(long startMillis, int count) {
    }

    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    @Override
    public RateLimitDecision tryAcquire(String key, int limit, Duration window) {
        long now = System.currentTimeMillis();
        long windowMs = Math.max(1, window.toMillis());
        Window updated = windows.compute(key, (k, current) -> {
            if (current == null || now - current.startMillis() >= windowMs) {
                return new Window(now, 1);
            }
            return new Window(current.startMillis(), current.count() + 1);
        });
        boolean allowed = updated.count() <= limit;
        int remaining = Math.max(0, limit - updated.count());
        long retryAfter = allowed ? 0 : Math.max(1, (windowMs - (now - updated.startMillis()) + 999) / 1000);
        return new RateLimitDecision(allowed, limit, remaining, retryAfter);
    }
}
