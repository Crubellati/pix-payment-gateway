package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.web.dto.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Enforces least-privilege scopes for API-key authenticated calls.
 *
 * <p>JWT sessions (and legacy API keys with no scopes) are unrestricted. A restricted API key that
 * calls an endpoint outside its scopes receives {@code 403 INSUFFICIENT_SCOPE} with the required
 * scope in {@code details}. Endpoints not explicitly mapped require the wildcard scope.</p>
 */
public class ApiKeyScopeFilter extends OncePerRequestFilter {

    private final ObjectMapper objectMapper;

    public ApiKeyScopeFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal
                && principal.isApiKey()) {
            String requiredScope = requiredScope(request.getMethod(), request.getRequestURI());
            if (requiredScope != null && !principal.hasScope(requiredScope)) {
                writeInsufficientScope(response, request.getRequestURI(), principal, requiredScope);
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    /**
     * Maps HTTP method + path to the scope required for a restricted API key.
     *
     * @return required scope, or {@code null} when the route imposes no extra scope
     */
    public static String requiredScope(String method, String rawPath) {
        if (method == null || rawPath == null) {
            return ApiScopes.WILDCARD;
        }
        String path = rawPath.length() > 1 && rawPath.endsWith("/")
                ? rawPath.substring(0, rawPath.length() - 1) : rawPath;
        if (!path.startsWith("/api/")) {
            return null;
        }
        boolean read = switch (method.toUpperCase(Locale.ROOT)) {
            case "GET", "HEAD", "OPTIONS" -> true;
            default -> false;
        };
        if (path.equals("/api/v1/auth/me")) {
            return null;
        }
        if (path.equals("/api/v1/api-keys") || path.startsWith("/api/v1/api-keys/")) {
            return ApiScopes.API_KEYS_MANAGE;
        }
        if (path.equals("/api/v1/charges") || path.startsWith("/api/v1/charges/")) {
            return read ? ApiScopes.CHARGES_READ : ApiScopes.CHARGES_WRITE;
        }
        if (path.equals("/api/v1/wallet") || path.startsWith("/api/v1/wallet/")) {
            return read ? ApiScopes.WALLET_READ : ApiScopes.WALLET_WRITE;
        }
        if (path.equals("/api/v1/webhooks") || path.startsWith("/api/v1/webhooks/")) {
            return read ? ApiScopes.WEBHOOKS_READ : ApiScopes.WEBHOOKS_WRITE;
        }
        if (path.equals("/api/v1/events")) {
            return ApiScopes.EVENTS_READ;
        }
        if (path.startsWith("/api/v1/demo/webhook-sink") || path.equals("/api/v1/psp/webhooks")) {
            return null;
        }
        if (path.startsWith("/api/v1/demo/")) {
            return ApiScopes.CHARGES_WRITE;
        }
        return ApiScopes.WILDCARD;
    }

    private void writeInsufficientScope(HttpServletResponse response, String path,
                                        AuthPrincipal principal, String requiredScope) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("requiredScope", requiredScope);
        details.put("grantedScopes", principal.scopes() == null
                ? List.of(ApiScopes.WILDCARD)
                : principal.scopes().stream().sorted().toList());
        ErrorResponse body = new ErrorResponse(Instant.now(), HttpServletResponse.SC_FORBIDDEN,
                "INSUFFICIENT_SCOPE",
                "API key is missing the required scope '" + requiredScope + "'",
                path, details);
        objectMapper.writeValue(response.getWriter(), body);
    }
}
