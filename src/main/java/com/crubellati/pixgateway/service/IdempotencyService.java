package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.domain.IdempotencyRecord;
import com.crubellati.pixgateway.repository.IdempotencyRecordRepository;
import com.crubellati.pixgateway.store.IdempotencyStore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Two-layer idempotency:
 *  1. Redis / in-memory store -> fast distributed lock + response cache (SET NX + TTL)
 *  2. Database table idempotency_keys (unique merchant_id + key) -> durable source of truth
 *
 * Same key + same payload  -> replays the original response (Idempotent-Replayed: true)
 * Same key + different body -> 422 IDEMPOTENCY_KEY_REUSED
 * Concurrent request with the same key -> waits briefly for the in-flight response, then 409.
 */
@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    private final IdempotencyStore store;
    private final IdempotencyRecordRepository repository;
    private final ObjectMapper objectMapper;
    private final AppProperties properties;
    private final Clock clock;

    public IdempotencyService(IdempotencyStore store,
                              IdempotencyRecordRepository repository,
                              ObjectMapper objectMapper,
                              AppProperties properties,
                              Clock clock) {
        this.store = store;
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.clock = clock;
    }

    public <T> IdempotentResult<T> execute(UUID merchantId,
                                           String idempotencyKey,
                                           String requestFingerprint,
                                           Class<T> responseType,
                                           Supplier<ApiResult<T>> action) {
        validateKey(idempotencyKey);
        String key = idempotencyKey.trim();
        String requestHash = HmacUtils.sha256Hex(requestFingerprint);
        String cacheKey = "resp:" + merchantId + ":" + key;
        String lockKey = merchantId + ":" + key;

        Optional<IdempotentResult<T>> earlyReplay = tryReplay(cacheKey, merchantId, key, requestHash, responseType);
        if (earlyReplay.isPresent()) {
            return earlyReplay.get();
        }

        Duration lockTtl = properties.getIdempotency().getLockTtl();
        boolean acquired = store.tryLock(lockKey, lockTtl);
        if (!acquired) {
            Instant deadline = clock.instant().plus(properties.getIdempotency().getWaitTimeout());
            while (!acquired && clock.instant().isBefore(deadline)) {
                try {
                    Thread.sleep(75);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                Optional<IdempotentResult<T>> replay = tryReplay(cacheKey, merchantId, key, requestHash, responseType);
                if (replay.isPresent()) {
                    return replay.get();
                }
                acquired = store.tryLock(lockKey, lockTtl);
            }
            if (!acquired) {
                throw ApiException.conflict("IDEMPOTENCY_IN_PROGRESS",
                        "A request with this Idempotency-Key is still being processed. Retry shortly.");
            }
        }

        try {
            // Double-check after acquiring the lock: a concurrent request may have completed meanwhile.
            Optional<IdempotentResult<T>> replayAfterLock = tryReplay(cacheKey, merchantId, key, requestHash, responseType);
            if (replayAfterLock.isPresent()) {
                return replayAfterLock.get();
            }

            ApiResult<T> result = action.get();
            String bodyJson = objectMapper.writeValueAsString(result.body());
            Instant now = clock.instant();
            StoredResponse stored = new StoredResponse(requestHash, result.status().value(), bodyJson);

            try {
                repository.saveAndFlush(IdempotencyRecord.create(
                        merchantId, key, requestHash, result.status().value(), bodyJson,
                        now, now.plus(properties.getIdempotency().getTtl())));
            } catch (DataIntegrityViolationException duplicate) {
                StoredResponse fromDb = repository.findByMerchantIdAndIdempotencyKey(merchantId, key)
                        .map(IdempotencyService::toStoredResponse)
                        .orElseThrow(() -> duplicate);
                return replay(fromDb, requestHash, responseType);
            }

            store.put(cacheKey, objectMapper.writeValueAsString(stored), properties.getIdempotency().getTtl());
            log.info("Idempotency key '{}' stored for merchant {} (status {})", key, merchantId, stored.status());
            return new IdempotentResult<>(objectMapper.readValue(bodyJson, responseType), stored.status(), false);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialize idempotent response", e);
        } finally {
            store.unlock(lockKey);
        }
    }

    private <T> Optional<IdempotentResult<T>> tryReplay(String cacheKey, UUID merchantId, String key,
                                                       String requestHash, Class<T> responseType) {
        return findStored(cacheKey, merchantId, key).map(stored -> replay(stored, requestHash, responseType));
    }

    private <T> IdempotentResult<T> replay(StoredResponse stored, String requestHash, Class<T> responseType) {
        if (!stored.requestHash().equals(requestHash)) {
            throw ApiException.unprocessable("IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used with a different request payload");
        }
        try {
            T body = objectMapper.readValue(stored.body(), responseType);
            return new IdempotentResult<>(body, stored.status(), true);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to deserialize stored idempotent response", e);
        }
    }

    private Optional<StoredResponse> findStored(String cacheKey, UUID merchantId, String key) {
        Optional<String> cached = store.get(cacheKey);
        if (cached.isPresent()) {
            try {
                return Optional.of(objectMapper.readValue(cached.get(), StoredResponse.class));
            } catch (Exception e) {
                log.warn("Discarding corrupted idempotency cache entry for key {}", key);
            }
        }
        Optional<IdempotencyRecord> fromDb = repository.findByMerchantIdAndIdempotencyKey(merchantId, key);
        if (fromDb.isPresent()) {
            StoredResponse stored = toStoredResponse(fromDb.get());
            try {
                store.put(cacheKey, objectMapper.writeValueAsString(stored), properties.getIdempotency().getTtl());
            } catch (Exception e) {
                log.warn("Unable to cache idempotency response for key {}", key);
            }
            return Optional.of(stored);
        }
        return Optional.empty();
    }

    private static StoredResponse toStoredResponse(IdempotencyRecord record) {
        return new StoredResponse(record.getRequestHash(), record.getResponseStatus(), record.getResponseBody());
    }

    private void validateKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("MISSING_IDEMPOTENCY_KEY", "Header Idempotency-Key is required");
        }
        String trimmed = idempotencyKey.trim();
        if (trimmed.length() < 8 || trimmed.length() > 128) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must have between 8 and 128 characters");
        }
    }

    public record ApiResult<T>(HttpStatus status, T body) {
    }

    public record IdempotentResult<T>(T body, int status, boolean replayed) {
    }

    public record StoredResponse(String requestHash, int status, String body) {
    }
}
