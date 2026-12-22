package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.config.AppProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitFilterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private AppProperties properties;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        properties = new AppProperties();
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setCapacity(100000);
        properties.getRateLimit().setAuthCapacity(1);
        properties.getRateLimit().setWindow(Duration.ofMinutes(1));
        properties.getRateLimit().setTrustForwardedFor(false);
        filter = new RateLimitFilter(new InMemoryRateLimiter(), properties, objectMapper);
    }

    private MockHttpServletResponse login(String remoteAddr, String forwardedFor, AtomicBoolean chainCalled) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setRemoteAddr(remoteAddr);
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> chainCalled.set(true);
        filter.doFilter(request, response, chain);
        return response;
    }

    @Test
    void forgedXForwardedForDoesNotBypassAuthRateLimitByDefault() throws Exception {
        AtomicBoolean first = new AtomicBoolean(false);
        AtomicBoolean second = new AtomicBoolean(false);

        MockHttpServletResponse ok = login("203.0.113.10", "198.51.100.1", first);
        MockHttpServletResponse blocked = login("203.0.113.10", "198.51.100.2", second);

        assertThat(first).isTrue();
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThat(second).isFalse();
        assertThat(blocked.getStatus()).isEqualTo(429);
        assertThat(blocked.getHeader("Retry-After")).isNotBlank();
        JsonNode body = objectMapper.readTree(blocked.getContentAsString());
        assertThat(body.get("code").asText()).isEqualTo("RATE_LIMIT_EXCEEDED");
    }

    @Test
    void trustedProxyCanUseXForwardedForAsClientIdentity() throws Exception {
        properties.getRateLimit().setTrustForwardedFor(true);

        AtomicBoolean first = new AtomicBoolean(false);
        AtomicBoolean second = new AtomicBoolean(false);
        AtomicBoolean third = new AtomicBoolean(false);

        assertThat(login("10.0.0.5", "203.0.113.1, 10.0.0.5", first).getStatus()).isEqualTo(200);
        assertThat(login("10.0.0.5", "203.0.113.2, 10.0.0.5", second).getStatus()).isEqualTo(200);
        MockHttpServletResponse blocked = login("10.0.0.5", "203.0.113.1", third);

        assertThat(first).isTrue();
        assertThat(second).isTrue();
        assertThat(third).isFalse();
        assertThat(blocked.getStatus()).isEqualTo(429);
    }
}
