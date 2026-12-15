package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.repository.MerchantRepository;
import com.crubellati.pixgateway.service.ApiKeyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Stateless authentication filter supporting:
 *  - JWT Bearer token (Authorization: Bearer <jwt>; also ?access_token= for the SSE endpoint)
 *  - API key (X-API-Key: pixk_...) for machine-to-machine integrations
 * Not a @Component on purpose (instantiated by SecurityConfig) to avoid double servlet registration.
 */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String SSE_PATH = "/api/v1/events";

    private final AuthenticatedMerchant jwtService;
    private final MerchantRepository merchantRepository;
    private final ApiKeyService apiKeyService;

    public JwtAuthenticationFilter(AuthenticatedMerchant jwtService,
                                   MerchantRepository merchantRepository,
                                   ApiKeyService apiKeyService) {
        this.jwtService = jwtService;
        this.merchantRepository = merchantRepository;
        this.apiKeyService = apiKeyService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            AuthPrincipal principal = resolveJwtPrincipal(request)
                    .or(() -> resolveApiKeyPrincipal(request))
                    .orElse(null);
            if (principal != null) {
                var authentication = new UsernamePasswordAuthenticationToken(
                        principal, null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + principal.role().name())));
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            }
        }
        filterChain.doFilter(request, response);
    }

    private Optional<AuthPrincipal> resolveJwtPrincipal(HttpServletRequest request) {
        String token = resolveToken(request);
        if (token == null) {
            return Optional.empty();
        }
        return jwtService.parse(token)
                .flatMap(claims -> merchantRepository.findById(claims.merchantId()))
                .map(merchant -> new AuthPrincipal(
                        merchant.getId(), merchant.getEmail(), merchant.getName(), merchant.getRole()));
    }

    private Optional<AuthPrincipal> resolveApiKeyPrincipal(HttpServletRequest request) {
        String apiKey = request.getHeader(ApiKeyService.API_KEY_HEADER);
        if (apiKey == null || apiKey.isBlank()) {
            return Optional.empty();
        }
        return apiKeyService.authenticate(apiKey);
    }

    private String resolveToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = header.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
        // EventSource (SSE) cannot send custom headers, so the stream endpoint also accepts ?access_token=
        if (SSE_PATH.equals(request.getRequestURI())) {
            String token = request.getParameter("access_token");
            return token == null || token.isBlank() ? null : token.trim();
        }
        return null;
    }
}
