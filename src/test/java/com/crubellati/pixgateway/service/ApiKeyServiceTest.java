package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.domain.ApiKey;
import com.crubellati.pixgateway.domain.Merchant;
import com.crubellati.pixgateway.domain.Role;
import com.crubellati.pixgateway.repository.ApiKeyRepository;
import com.crubellati.pixgateway.repository.MerchantRepository;
import com.crubellati.pixgateway.security.ApiScopes;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.web.dto.ApiKeyResponse;
import com.crubellati.pixgateway.web.dto.CreateApiKeyRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ApiKeyServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    private ApiKeyRepository apiKeyRepository;
    private MerchantRepository merchantRepository;
    private ApiKeyService service;
    private final AuthPrincipal principal = new AuthPrincipal(UUID.randomUUID(), "m@test.dev", "Merchant", Role.MERCHANT);

    @BeforeEach
    void setUp() {
        apiKeyRepository = mock(ApiKeyRepository.class);
        merchantRepository = mock(MerchantRepository.class);
        service = new ApiKeyService(apiKeyRepository, merchantRepository, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void createReturnsRawKeyOnceAndPersistsOnlyItsHashAndDisplayPrefix() {
        ApiKeyResponse response = service.createApiKey(principal, new CreateApiKeyRequest("  CI pipeline  "));

        assertThat(response.apiKey()).startsWith(ApiKeyService.KEY_PREFIX).hasSize(53);
        assertThat(response.keyPrefix()).isEqualTo(response.apiKey().substring(0, 12));
        assertThat(response.name()).isEqualTo("CI pipeline");
        assertThat(response.active()).isTrue();
        assertThat(response.createdAt()).isEqualTo(NOW);
        // No scopes requested -> full access, no expiry, never used yet
        assertThat(response.scopes()).containsExactly(ApiScopes.WILDCARD);
        assertThat(response.expiresAt()).isNull();
        assertThat(response.lastUsedAt()).isNull();

        ArgumentCaptor<ApiKey> captor = ArgumentCaptor.forClass(ApiKey.class);
        verify(apiKeyRepository).save(captor.capture());
        ApiKey saved = captor.getValue();
        assertThat(saved.getKeyHash()).isEqualTo(HmacUtils.sha256Hex(response.apiKey())).hasSize(64);
        assertThat(saved.getKeyHash()).isNotEqualTo(response.apiKey()).doesNotContain(response.apiKey());
        assertThat(saved.getKeyPrefix()).isEqualTo(response.keyPrefix());
        assertThat(saved.getMerchantId()).isEqualTo(principal.merchantId());
        assertThat(saved.isActive()).isTrue();
        assertThat(saved.getCreatedAt()).isEqualTo(NOW);
        assertThat(saved.getScopes()).isEqualTo(ApiScopes.WILDCARD);
        assertThat(saved.getExpiresAt()).isNull();
    }

    @Test
    void createGeneratesDistinctKeysAndHashes() {
        ApiKeyResponse first = service.createApiKey(principal, new CreateApiKeyRequest("first"));
        ApiKeyResponse second = service.createApiKey(principal, new CreateApiKeyRequest("second"));

        assertThat(first.apiKey()).isNotEqualTo(second.apiKey());
        assertThat(HmacUtils.sha256Hex(first.apiKey())).isNotEqualTo(HmacUtils.sha256Hex(second.apiKey()));
    }

    @Test
    void createWithExplicitScopesNormalizesAndPersistsThem() {
        ApiKeyResponse response = service.createApiKey(principal, new CreateApiKeyRequest(
                "readonly", List.of(" Wallet:Read ", "charges:read", "charges:read", ""), null));

        assertThat(response.scopes()).containsExactly("charges:read", "wallet:read");

        ArgumentCaptor<ApiKey> captor = ArgumentCaptor.forClass(ApiKey.class);
        verify(apiKeyRepository).save(captor.capture());
        assertThat(captor.getValue().getScopes()).isEqualTo("charges:read,wallet:read");
    }

    @Test
    void createTreatsWildcardAsFullAccessAndRejectsUnknownScopes() {
        ApiKeyResponse wildcard = service.createApiKey(principal, new CreateApiKeyRequest(
                "full", List.of("charges:read", "*"), null));
        assertThat(wildcard.scopes()).containsExactly("*");

        assertThatThrownBy(() -> service.createApiKey(principal, new CreateApiKeyRequest(
                "bad", List.of("charges:delete"), null)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(ex.getCode()).isEqualTo("UNKNOWN_API_SCOPE");
                });
        verify(apiKeyRepository, times(1)).save(any());
    }

    @Test
    void createWithExpirySetsExpiresAtAndRejectsOutOfRangeValues() {
        ApiKeyResponse response = service.createApiKey(principal, new CreateApiKeyRequest(
                "temp", List.of("wallet:read"), 30));
        assertThat(response.expiresAt()).isEqualTo(NOW.plus(Duration.ofDays(30)));

        for (int invalid : new int[]{0, -1, 3651}) {
            assertThatThrownBy(() -> service.createApiKey(principal, new CreateApiKeyRequest(
                    "bad-expiry", null, invalid)))
                    .isInstanceOfSatisfying(ApiException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                        assertThat(ex.getCode()).isEqualTo("INVALID_API_KEY_EXPIRY");
                    });
        }
    }

    @Test
    void listNeverExposesRawKeyOrHash() {
        ApiKey key = ApiKey.create(principal.merchantId(), "deploy", "pixk_abc1234", "a".repeat(64), NOW);
        when(apiKeyRepository.findByMerchantIdOrderByCreatedAtDesc(principal.merchantId())).thenReturn(List.of(key));

        List<ApiKeyResponse> keys = service.listApiKeys(principal);

        assertThat(keys).hasSize(1);
        assertThat(keys.getFirst().apiKey()).isNull();
        assertThat(keys.getFirst().keyPrefix()).isEqualTo("pixk_abc1234");
        assertThat(keys.getFirst().name()).isEqualTo("deploy");
        assertThat(keys.getFirst().active()).isTrue();
        assertThat(keys.getFirst().scopes()).containsExactly("*");
    }

    @Test
    void revokeOwnKeyDeactivatesItOnceAndIsIdempotent() {
        ApiKey key = ApiKey.create(principal.merchantId(), "deploy", "pixk_abc1234", "a".repeat(64), NOW.minusSeconds(60));
        when(apiKeyRepository.findByIdAndMerchantId(key.getId(), principal.merchantId())).thenReturn(Optional.of(key));

        ApiKeyResponse first = service.revokeApiKey(principal, key.getId());
        ApiKeyResponse second = service.revokeApiKey(principal, key.getId());

        assertThat(first.active()).isFalse();
        assertThat(first.revokedAt()).isEqualTo(NOW);
        assertThat(second.active()).isFalse();
        assertThat(second.revokedAt()).isEqualTo(NOW);
        verify(apiKeyRepository, times(1)).save(key);
    }

    @Test
    void revokeUnknownOrForeignKeyReturnsNotFound() {
        UUID keyId = UUID.randomUUID();
        when(apiKeyRepository.findByIdAndMerchantId(keyId, principal.merchantId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.revokeApiKey(principal, keyId))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(ex.getCode()).isEqualTo("API_KEY_NOT_FOUND");
                });
        verify(apiKeyRepository, never()).save(any());
    }

    @Test
    void authenticateValidKeyLooksUpByHashAndReturnsScopedMerchantPrincipal() {
        String rawKey = "pixk_test-fixture-0123456789abcdef0123456789abcdef";
        String hash = HmacUtils.sha256Hex(rawKey);
        Merchant merchant = Merchant.create("Merchant", "m@test.dev", "hash", Role.MERCHANT, "m@test.dev", NOW);
        ApiKey key = ApiKey.create(merchant.getId(), "deploy", rawKey.substring(0, 12), hash,
                "charges:read,wallet:read", null, NOW);
        when(apiKeyRepository.findByKeyHashAndActiveTrue(hash)).thenReturn(Optional.of(key));
        when(merchantRepository.findById(merchant.getId())).thenReturn(Optional.of(merchant));

        Optional<AuthPrincipal> authenticated = service.authenticate(rawKey);

        AuthPrincipal expected = new AuthPrincipal(merchant.getId(), merchant.getEmail(), merchant.getName(),
                merchant.getRole(), Set.of("charges:read", "wallet:read"), key.getId());
        assertThat(authenticated).contains(expected);
        assertThat(authenticated.orElseThrow().isApiKey()).isTrue();
        assertThat(authenticated.orElseThrow().hasScope("charges:read")).isTrue();
        assertThat(authenticated.orElseThrow().hasScope("charges:write")).isFalse();
        verify(apiKeyRepository).findByKeyHashAndActiveTrue(hash);
        verify(apiKeyRepository, never()).findByKeyHashAndActiveTrue(rawKey);
        // First successful use records lastUsedAt
        assertThat(key.getLastUsedAt()).isEqualTo(NOW);
        verify(apiKeyRepository).save(key);
    }

    @Test
    void authenticateLegacyKeyWithoutScopesGetsWildcardAccess() {
        String rawKey = "pixk_legacy-fixture-0123456789abcdef0123456789abcdef";
        String hash = HmacUtils.sha256Hex(rawKey);
        Merchant merchant = Merchant.create("Merchant", "m@test.dev", "hash", Role.MERCHANT, "m@test.dev", NOW);
        ApiKey key = ApiKey.create(merchant.getId(), "legacy", rawKey.substring(0, 12), hash, NOW);
        when(apiKeyRepository.findByKeyHashAndActiveTrue(hash)).thenReturn(Optional.of(key));
        when(merchantRepository.findById(merchant.getId())).thenReturn(Optional.of(merchant));

        AuthPrincipal principal = service.authenticate(rawKey).orElseThrow();

        assertThat(principal.scopes()).containsExactly("*");
        assertThat(principal.hasScope("api-keys:manage")).isTrue();
    }

    @Test
    void authenticateRejectsExpiredKeys() {
        String rawKey = "pixk_expired-fixture-0123456789abcdef0123456789abcdef";
        String hash = HmacUtils.sha256Hex(rawKey);
        Merchant merchant = Merchant.create("Merchant", "m@test.dev", "hash", Role.MERCHANT, "m@test.dev", NOW);
        ApiKey key = ApiKey.create(merchant.getId(), "expired", rawKey.substring(0, 12), hash,
                "wallet:read", NOW, NOW);
        when(apiKeyRepository.findByKeyHashAndActiveTrue(hash)).thenReturn(Optional.of(key));

        assertThat(service.authenticate(rawKey)).isEmpty();
        verifyNoInteractions(merchantRepository);
        verify(apiKeyRepository, never()).save(any());
    }

    @Test
    void authenticateThrottlesLastUsedWriteToOncePerMinute() {
        String rawKey = "pixk_throttle-fixture-0123456789abcdef0123456789abcdef";
        String hash = HmacUtils.sha256Hex(rawKey);
        Merchant merchant = Merchant.create("Merchant", "m@test.dev", "hash", Role.MERCHANT, "m@test.dev", NOW);
        ApiKey recentlyUsed = ApiKey.create(merchant.getId(), "deploy", rawKey.substring(0, 12), hash,
                "wallet:read", null, NOW.minusSeconds(120));
        recentlyUsed.markUsed(NOW.minusSeconds(30));
        when(apiKeyRepository.findByKeyHashAndActiveTrue(hash)).thenReturn(Optional.of(recentlyUsed));
        when(merchantRepository.findById(merchant.getId())).thenReturn(Optional.of(merchant));

        service.authenticate(rawKey);

        assertThat(recentlyUsed.getLastUsedAt()).isEqualTo(NOW.minusSeconds(30));
        verify(apiKeyRepository, never()).save(any());
    }

    @Test
    void authenticateRejectsBlankOversizedUnknownAndRevokedKeys() {
        assertThat(service.authenticate(null)).isEmpty();
        assertThat(service.authenticate("   ")).isEmpty();
        assertThat(service.authenticate("pixk_" + "a".repeat(200))).isEmpty();
        verifyNoInteractions(apiKeyRepository, merchantRepository);

        String unknown = "pixk_unknown-key";
        when(apiKeyRepository.findByKeyHashAndActiveTrue(anyString())).thenReturn(Optional.empty());
        assertThat(service.authenticate(unknown)).isEmpty();
        verify(apiKeyRepository).findByKeyHashAndActiveTrue(HmacUtils.sha256Hex(unknown));
    }
}
