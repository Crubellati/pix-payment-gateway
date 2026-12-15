package com.crubellati.pixgateway.security;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/** Distributed fixed-window rate limiter backed by an atomic Redis Lua script. */
@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
public class RedisRateLimiter implements RateLimiter {

    private static final DefaultRedisScript<Long> INCR_WITH_TTL = new DefaultRedisScript<>(
            """
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return current
            """, Long.class);

    private final StringRedisTemplate redisTemplate;

    public RedisRateLimiter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public RateLimitDecision tryAcquire(String key, int limit, Duration window) {
        long windowMs = Math.max(1, window.toMillis());
        Long count = redisTemplate.execute(INCR_WITH_TTL, List.of("pix:rl:" + key), String.valueOf(windowMs));
        long current = count == null ? 0 : count;
        boolean allowed = current <= limit;
        int remaining = (int) Math.max(0, limit - current);
        long retryAfter = allowed ? 0 : Math.max(1, (windowMs + 999) / 1000);
        return new RateLimitDecision(allowed, limit, remaining, retryAfter);
    }
}
