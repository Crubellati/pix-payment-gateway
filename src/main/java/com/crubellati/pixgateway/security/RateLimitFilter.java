package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.config.AppProperties;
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
import java.util.Map;

/**
 * Rate limiting filter:
 *  - /api/v1/auth/**  -> per client IP (brute-force protection)
 *  - other /api/**    -> per authenticated merchant
 *  - machine-to-machine callbacks (PSP webhooks, demo sink) are not limited here.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimiter rateLimiter;
    private final AppProperties properties;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(RateLimiter rateLimiter, AppProperties properties, ObjectMapper objectMapper) {
        this.rateLimiter = rateLimiter;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        AppProperties.RateLimit config = properties.getRateLimit();
        String path = request.getRequestURI();
        if (!config.isEnabled()
                || !path.startsWith("/api/")
                || path.startsWith("/api/v1/psp/webhooks")
                || path.startsWith("/api/v1/demo/webhook-sink")) {
            filterChain.doFilter(request, response);
            return;
        }

        RateLimitDecision decision = null;
        if (path.startsWith("/api/v1/auth/")) {
            decision = rateLimiter.tryAcquire("auth:" + clientIp(request), config.getAuthCapacity(), config.getWindow());
        } else {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
                decision = rateLimiter.tryAcquire("api:" + principal.merchantId(), config.getCapacity(), config.getWindow());
            }
        }

        if (decision == null) {
            filterChain.doFilter(request, response);
            return;
        }

        response.setHeader("X-RateLimit-Limit", String.valueOf(decision.limit()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(decision.remaining()));

        if (!decision.allowed()) {
            response.setStatus(429);
            response.setHeader("Retry-After", String.valueOf(decision.retryAfterSeconds()));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("timestamp", Instant.now().toString());
            body.put("status", 429);
            body.put("code", "RATE_LIMIT_EXCEEDED");
            body.put("message", "Too many requests. Retry after " + decision.retryAfterSeconds() + " second(s).");
            body.put("path", path);
            objectMapper.writeValue(response.getWriter(), body);
            return;
        }

        filterChain.doFilter(request, response);
    }

    private String clientIp(HttpServletRequest request) {
        // X-Forwarded-For is client-controlled unless the gateway runs behind a trusted reverse proxy
        if (properties.getRateLimit().isTrustForwardedFor()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
        }
        return request.getRemoteAddr();
    }
}
