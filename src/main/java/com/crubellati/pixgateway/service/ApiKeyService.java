package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.domain.ApiKey;
import com.crubellati.pixgateway.repository.ApiKeyRepository;
import com.crubellati.pixgateway.repository.MerchantRepository;
import com.crubellati.pixgateway.security.ApiScopes;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.web.dto.ApiKeyResponse;
import com.crubellati.pixgateway.web.dto.CreateApiKeyRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Machine-to-machine API keys:
 *  - raw key format "pixk_" + 48 random hex chars, returned only once at creation
 *  - only the SHA-256 hash (plus a short display prefix) is stored, so a database leak does not expose usable keys
 *  - optional least-privilege scopes (default "*" = full access) and optional expiry
 *  - revoked or expired keys are rejected immediately by the authentication filter
 *  - lastUsedAt is updated at most once per minute to avoid write amplification on every request
 */
@Service
public class ApiKeyService {

    public static final String API_KEY_HEADER = "X-API-Key";
    public static final String KEY_PREFIX = "pixk_";
    private static final int DISPLAY_PREFIX_LENGTH = 12;
    private static final int RANDOM_HEX_BYTES = 24;
    private static final int MAX_INPUT_LENGTH = 128;
    private static final int MAX_EXPIRY_DAYS = 3650;
    private static final Duration LAST_USED_UPDATE_INTERVAL = Duration.ofMinutes(1);

    private static final Logger log = LoggerFactory.getLogger(ApiKeyService.class);

    private final ApiKeyRepository apiKeyRepository;
    private final MerchantRepository merchantRepository;
    private final Clock clock;

    public ApiKeyService(ApiKeyRepository apiKeyRepository, MerchantRepository merchantRepository, Clock clock) {
        this.apiKeyRepository = apiKeyRepository;
        this.merchantRepository = merchantRepository;
        this.clock = clock;
    }

    @Transactional
    public ApiKeyResponse createApiKey(AuthPrincipal principal, CreateApiKeyRequest request) {
        String scopes = ApiScopes.normalize(request.scopes());
        Instant now = clock.instant();
        Instant expiresAt = resolveExpiry(request.expiresInDays(), now);
        String rawKey = KEY_PREFIX + HmacUtils.randomHex(RANDOM_HEX_BYTES);
        String hash = HmacUtils.sha256Hex(rawKey);
        String displayPrefix = rawKey.substring(0, DISPLAY_PREFIX_LENGTH);
        ApiKey apiKey = ApiKey.create(principal.merchantId(), request.name().trim(), displayPrefix, hash,
                scopes, expiresAt, now);
        apiKeyRepository.save(apiKey);
        log.info("API key '{}' created for merchant {} (prefix {}, scopes {}, expiresAt {})",
                apiKey.getName(), principal.merchantId(), displayPrefix, scopes, expiresAt);
        return ApiKeyResponse.from(apiKey, rawKey);
    }

    @Transactional(readOnly = true)
    public List<ApiKeyResponse> listApiKeys(AuthPrincipal principal) {
        return apiKeyRepository.findByMerchantIdOrderByCreatedAtDesc(principal.merchantId())
                .stream()
                .map(key -> ApiKeyResponse.from(key, null))
                .toList();
    }

    @Transactional
    public ApiKeyResponse revokeApiKey(AuthPrincipal principal, UUID apiKeyId) {
        ApiKey apiKey = apiKeyRepository.findByIdAndMerchantId(apiKeyId, principal.merchantId())
                .orElseThrow(() -> ApiException.notFound("API_KEY_NOT_FOUND", "API key not found"));
        if (apiKey.isActive()) {
            apiKey.revoke(clock.instant());
            apiKeyRepository.save(apiKey);
            log.info("API key {} (prefix {}) revoked for merchant {}", apiKey.getId(), apiKey.getKeyPrefix(), principal.merchantId());
        }
        return ApiKeyResponse.from(apiKey, null);
    }

    @Transactional
    public Optional<AuthPrincipal> authenticate(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank() || rawApiKey.length() > MAX_INPUT_LENGTH) {
            return Optional.empty();
        }
        String hash = HmacUtils.sha256Hex(rawApiKey.trim());
        Instant now = clock.instant();
        return apiKeyRepository.findByKeyHashAndActiveTrue(hash)
                .filter(key -> {
                    if (key.isExpired(now)) {
                        log.debug("Rejected expired API key {} (prefix {})", key.getId(), key.getKeyPrefix());
                        return false;
                    }
                    return true;
                })
                .flatMap(key -> merchantRepository.findById(key.getMerchantId())
                        .map(merchant -> {
                            touchLastUsed(key, now);
                            return new AuthPrincipal(merchant.getId(), merchant.getEmail(), merchant.getName(),
                                    merchant.getRole(), ApiScopes.parse(key.getScopes()), key.getId());
                        }));
    }

    private void touchLastUsed(ApiKey key, Instant now) {
        Instant last = key.getLastUsedAt();
        if (last == null || !last.isAfter(now.minus(LAST_USED_UPDATE_INTERVAL))) {
            key.markUsed(now);
            apiKeyRepository.save(key);
        }
    }

    private static Instant resolveExpiry(Integer expiresInDays, Instant now) {
        if (expiresInDays == null) {
            return null;
        }
        if (expiresInDays < 1 || expiresInDays > MAX_EXPIRY_DAYS) {
            throw ApiException.badRequest("INVALID_API_KEY_EXPIRY",
                    "expiresInDays must be between 1 and " + MAX_EXPIRY_DAYS);
        }
        return now.plus(Duration.ofDays(expiresInDays));
    }
}
