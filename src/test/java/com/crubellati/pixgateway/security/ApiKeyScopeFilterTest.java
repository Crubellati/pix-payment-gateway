package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.domain.Role;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyScopeFilterTest {

    private final ObjectMapper objectMapper = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private ApiKeyScopeFilter filter;

    @BeforeEach
    void setUp() {
        filter = new ApiKeyScopeFilter(objectMapper);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private AuthPrincipal apiKeyPrincipal(String... scopes) {
        return new AuthPrincipal(UUID.randomUUID(), "m@test.dev", "Merchant", Role.MERCHANT,
                Set.of(scopes), UUID.randomUUID());
    }

    private void authenticate(AuthPrincipal principal) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    private MockHttpServletResponse run(String method, String path, AtomicBoolean chainCalled) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> chainCalled.set(true);
        filter.doFilter(request, response, chain);
        return response;
    }

    @Test
    void scopedKeyIsDeniedWith403InsufficientScopeOnWriteEndpoint() throws Exception {
        authenticate(apiKeyPrincipal("charges:read", "wallet:read"));
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        MockHttpServletResponse response = run("POST", "/api/v1/charges", chainCalled);

        assertThat(chainCalled).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(body.get("code").asText()).isEqualTo("INSUFFICIENT_SCOPE");
        assertThat(body.get("status").asInt()).isEqualTo(403);
        assertThat(body.get("path").asText()).isEqualTo("/api/v1/charges");
        assertThat(body.get("details").get("requiredScope").asText()).isEqualTo("charges:write");
        assertThat(body.get("details").get("grantedScopes")).extracting(JsonNode::asText)
                .containsExactly("charges:read", "wallet:read");
    }

    @Test
    void scopedKeyPassesWhenItHoldsTheRequiredScope() throws Exception {
        authenticate(apiKeyPrincipal("charges:read", "wallet:read"));
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        MockHttpServletResponse response = run("GET", "/api/v1/charges", chainCalled);

        assertThat(chainCalled).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void wildcardKeyAndJwtPrincipalAreUnrestricted() throws Exception {
        authenticate(apiKeyPrincipal("*"));
        AtomicBoolean wildcardChain = new AtomicBoolean(false);
        run("POST", "/api/v1/charges", wildcardChain);
        assertThat(wildcardChain).isTrue();

        SecurityContextHolder.clearContext();
        authenticate(new AuthPrincipal(UUID.randomUUID(), "jwt@test.dev", "JWT", Role.MERCHANT));
        AtomicBoolean jwtChain = new AtomicBoolean(false);
        run("POST", "/api/v1/charges", jwtChain);
        assertThat(jwtChain).isTrue();
    }

    @Test
    void unauthenticatedRequestsArePassedThroughToSecurity() throws Exception {
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        run("POST", "/api/v1/charges", chainCalled);

        assertThat(chainCalled).isTrue();
    }

    @Test
    void unmappedApiPathsRequireWildcardScope() throws Exception {
        authenticate(apiKeyPrincipal("charges:read"));
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        MockHttpServletResponse response = run("GET", "/api/v1/something-new", chainCalled);

        assertThat(chainCalled).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(body.get("details").get("requiredScope").asText()).isEqualTo("*");
    }

    @Test
    void requiredScopeMappingCoversTheApiSurface() {
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/charges")).isEqualTo("charges:read");
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/charges/ABC/qrcode")).isEqualTo("charges:read");
        assertThat(ApiKeyScopeFilter.requiredScope("POST", "/api/v1/charges")).isEqualTo("charges:write");
        assertThat(ApiKeyScopeFilter.requiredScope("POST", "/api/v1/charges/ABC/refund")).isEqualTo("charges:write");
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/wallet")).isEqualTo("wallet:read");
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/wallet/ledger")).isEqualTo("wallet:read");
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/wallet/reconciliation")).isEqualTo("wallet:read");
        assertThat(ApiKeyScopeFilter.requiredScope("POST", "/api/v1/wallet/payouts")).isEqualTo("wallet:write");
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/webhooks/subscriptions")).isEqualTo("webhooks:read");
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/webhooks/deliveries/stats")).isEqualTo("webhooks:read");
        assertThat(ApiKeyScopeFilter.requiredScope("POST", "/api/v1/webhooks/subscriptions")).isEqualTo("webhooks:write");
        assertThat(ApiKeyScopeFilter.requiredScope("DELETE", "/api/v1/webhooks/subscriptions/1")).isEqualTo("webhooks:write");
        assertThat(ApiKeyScopeFilter.requiredScope("POST", "/api/v1/webhooks/deliveries/replay-dead-letters")).isEqualTo("webhooks:write");
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/api-keys")).isEqualTo("api-keys:manage");
        assertThat(ApiKeyScopeFilter.requiredScope("DELETE", "/api/v1/api-keys/1/")).isEqualTo("api-keys:manage");
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/events")).isEqualTo("events:read");
        assertThat(ApiKeyScopeFilter.requiredScope("POST", "/api/v1/demo/psp/ABC/pay")).isEqualTo("charges:write");
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/auth/me")).isNull();
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/actuator/health")).isNull();
        assertThat(ApiKeyScopeFilter.requiredScope("GET", "/api/v1/unknown")).isEqualTo("*");
    }

    @Test
    void errorBodyIsSerializableWithTimestamp() throws Exception {
        authenticate(apiKeyPrincipal("wallet:read"));
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        MockHttpServletResponse response = run("GET", "/api/v1/charges", chainCalled);

        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(Instant.parse(body.get("timestamp").asText())).isNotNull();
        assertThat(body.get("message").asText()).contains("charges:read");
        assertThat(response.getContentType()).startsWith("application/json");
    }
}
