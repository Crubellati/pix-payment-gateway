package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.domain.Merchant;
import com.crubellati.pixgateway.domain.Role;
import com.crubellati.pixgateway.repository.MerchantRepository;
import com.crubellati.pixgateway.service.ApiKeyService;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class JwtAuthenticationFilterTest {

    private AuthenticatedMerchant jwtService;
    private MerchantRepository merchantRepository;
    private ApiKeyService apiKeyService;
    private JwtAuthenticationFilter filter;
    private Merchant merchant;
    private AuthPrincipal principal;

    @BeforeEach
    void setUp() {
        jwtService = mock(AuthenticatedMerchant.class);
        merchantRepository = mock(MerchantRepository.class);
        apiKeyService = mock(ApiKeyService.class);
        filter = new JwtAuthenticationFilter(jwtService, merchantRepository, apiKeyService);
        merchant = Merchant.create("Loja", "loja@exemplo.com", "hash", Role.MERCHANT, "loja@exemplo.com", Instant.now());
        principal = new AuthPrincipal(merchant.getId(), merchant.getEmail(), merchant.getName(), merchant.getRole());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void runFilter(MockHttpServletRequest request, AtomicBoolean chainCalled) throws Exception {
        FilterChain chain = (req, res) -> chainCalled.set(true);
        filter.doFilter(request, new MockHttpServletResponse(), chain);
    }

    @Test
    void bearerTokenAuthenticatesMerchantWithRoleAuthority() throws Exception {
        when(jwtService.parse("jwt-token")).thenReturn(Optional.of(
                new AuthenticatedMerchant.JwtClaims(merchant.getId(), merchant.getEmail(), merchant.getName(), "MERCHANT")));
        when(merchantRepository.findById(merchant.getId())).thenReturn(Optional.of(merchant));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/wallet");
        request.addHeader("Authorization", "Bearer jwt-token");
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        runFilter(request, chainCalled);

        assertThat(chainCalled).isTrue();
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication).isNotNull();
        assertThat(authentication.getPrincipal()).isEqualTo(principal);
        assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_MERCHANT");
        verifyNoInteractions(apiKeyService);
    }

    @Test
    void apiKeyHeaderAuthenticatesMerchantWithoutJwt() throws Exception {
        when(apiKeyService.authenticate("pixk_test_key")).thenReturn(Optional.of(principal));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/wallet");
        request.addHeader("X-API-Key", "pixk_test_key");
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        runFilter(request, chainCalled);

        assertThat(chainCalled).isTrue();
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication).isNotNull();
        assertThat(authentication.getPrincipal()).isEqualTo(principal);
        assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_MERCHANT");
        verifyNoInteractions(jwtService);
    }

    @Test
    void invalidJwtFallsBackToApiKeyHeader() throws Exception {
        when(jwtService.parse("bad-token")).thenReturn(Optional.empty());
        when(apiKeyService.authenticate("pixk_test_key")).thenReturn(Optional.of(principal));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/wallet");
        request.addHeader("Authorization", "Bearer bad-token");
        request.addHeader("X-API-Key", "pixk_test_key");

        runFilter(request, new AtomicBoolean(false));

        assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal()).isEqualTo(principal);
    }

    @Test
    void missingOrInvalidCredentialsLeaveRequestUnauthenticated() throws Exception {
        when(jwtService.parse("bad-token")).thenReturn(Optional.empty());
        when(apiKeyService.authenticate("pixk_invalid")).thenReturn(Optional.empty());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/wallet");
        request.addHeader("Authorization", "Bearer bad-token");
        request.addHeader("X-API-Key", "pixk_invalid");
        AtomicBoolean chainCalled = new AtomicBoolean(false);

        runFilter(request, chainCalled);

        assertThat(chainCalled).isTrue();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void sseEndpointAcceptsAccessTokenQueryParameterButOtherPathsDoNot() throws Exception {
        when(jwtService.parse("sse-jwt")).thenReturn(Optional.of(
                new AuthenticatedMerchant.JwtClaims(merchant.getId(), merchant.getEmail(), merchant.getName(), "MERCHANT")));
        when(merchantRepository.findById(merchant.getId())).thenReturn(Optional.of(merchant));

        MockHttpServletRequest sseRequest = new MockHttpServletRequest("GET", "/api/v1/events");
        sseRequest.setParameter("access_token", "sse-jwt");
        runFilter(sseRequest, new AtomicBoolean(false));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal()).isEqualTo(principal);

        SecurityContextHolder.clearContext();
        org.mockito.Mockito.clearInvocations(jwtService);
        MockHttpServletRequest otherRequest = new MockHttpServletRequest("GET", "/api/v1/wallet");
        otherRequest.setParameter("access_token", "sse-jwt");
        runFilter(otherRequest, new AtomicBoolean(false));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(jwtService, never()).parse(anyString());
    }

    @Test
    void existingAuthenticationIsPreserved() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(principal, null, java.util.List.of()));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/wallet");
        request.addHeader("X-API-Key", "pixk_should_not_be_checked");

        runFilter(request, new AtomicBoolean(false));

        verifyNoInteractions(jwtService, apiKeyService, merchantRepository);
        assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal()).isEqualTo(principal);
    }
}
