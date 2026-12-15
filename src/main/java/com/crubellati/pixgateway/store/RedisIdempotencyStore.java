package com.crubellati.pixgateway.store;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/** Redis-backed idempotency store (distributed lock + response cache). */
@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
public class RedisIdempotencyStore implements IdempotencyStore {

    private static final String PREFIX = "pix:idem:";

    private final StringRedisTemplate redisTemplate;

    public RedisIdempotencyStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public boolean tryLock(String key, Duration ttl) {
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(PREFIX + "lock:" + key, "1", ttl);
        return Boolean.TRUE.equals(acquired);
    }

    @Override
    public void unlock(String key) {
        redisTemplate.delete(PREFIX + "lock:" + key);
    }

    @Override
    public Optional<String> get(String key) {
        return Optional.ofNullable(redisTemplate.opsForValue().get(PREFIX + key));
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        redisTemplate.opsForValue().set(PREFIX + key, value, ttl);
    }
}
