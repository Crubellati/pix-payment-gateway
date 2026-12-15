package com.crubellati.pixgateway.store;

import java.time.Duration;
import java.util.Optional;

public interface IdempotencyStore {

    boolean tryLock(String key, Duration ttl);

    void unlock(String key);

    Optional<String> get(String key);

    void put(String key, String value, Duration ttl);
}
