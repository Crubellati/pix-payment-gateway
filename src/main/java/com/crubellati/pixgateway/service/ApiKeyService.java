package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.domain.ApiKey;
import com.crubellati.pixgateway.repository.ApiKeyRepository;
import com.crubellati.pixgateway.repository.MerchantRepository;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.web.dto.ApiKeyResponse;
import com.crubellati.pixgateway.web.dto.CreateApiKeyRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Machine-to-machine API keys:
 *  - raw key format "pixk_" + 48 random hex chars, returned only once at creation
 *  - only the SHA-256 hash (plus a short display prefix) is stored, so a database leak does not expose usable keys
 *  - revoked keys are rejected immediately by the authentication filter
 */
@Service
public class ApiKeyService {

    public static final String API_KEY_HEADER = "X-API-Key";
    public static final String KEY_PREFIX = "pixk_";
    private static final int DISPLAY_PREFIX_LENGTH = 12;
    private static final int RANDOM_HEX_BYTES = 24;
    private static final int MAX_INPUT_LENGTH = 128;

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
        String rawKey = KEY_PREFIX + HmacUtils.randomHex(RANDOM_HEX_BYTES);
        String hash = HmacUtils.sha256Hex(rawKey);
        String displayPrefix = rawKey.substring(0, DISPLAY_PREFIX_LENGTH);
        ApiKey apiKey = ApiKey.create(principal.merchantId(), request.name().trim(), displayPrefix, hash, clock.instant());
        apiKeyRepository.save(apiKey);
        log.info("API key '{}' created for merchant {} (prefix {})", apiKey.getName(), principal.merchantId(), displayPrefix);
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

    @Transactional(readOnly = true)
    public Optional<AuthPrincipal> authenticate(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank() || rawApiKey.length() > MAX_INPUT_LENGTH) {
            return Optional.empty();
        }
        String hash = HmacUtils.sha256Hex(rawApiKey.trim());
        return apiKeyRepository.findByKeyHashAndActiveTrue(hash)
                .flatMap(key -> merchantRepository.findById(key.getMerchantId()))
                .map(merchant -> new AuthPrincipal(merchant.getId(), merchant.getEmail(), merchant.getName(), merchant.getRole()));
    }
}
