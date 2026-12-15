package com.crubellati.pixgateway.store;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory idempotency store used by the local/demo profile. */
@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "false", matchIfMissing = true)
public class InMemoryIdempotencyStore implements IdempotencyStore {

    private record Entry(String value, long expiresAtMillis) {
        boolean expired(long now) {
            return now >= expiresAtMillis;
        }
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    @Override
    public boolean tryLock(String key, Duration ttl) {
        String lockKey = "lock:" + key;
        long now = System.currentTimeMillis();
        entries.entrySet().removeIf(e -> e.getValue().expired(now));
        return entries.putIfAbsent(lockKey, new Entry("1", now + ttl.toMillis())) == null;
    }

    @Override
    public void unlock(String key) {
        entries.remove("lock:" + key);
    }

    @Override
    public Optional<String> get(String key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (entry.expired(System.currentTimeMillis())) {
            entries.remove(key, entry);
            return Optional.empty();
        }
        return Optional.of(entry.value());
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        entries.put(key, new Entry(value, System.currentTimeMillis() + ttl.toMillis()));
    }
}
