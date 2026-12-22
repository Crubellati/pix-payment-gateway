package com.crubellati.pixgateway.config;

import com.crubellati.pixgateway.repository.MerchantRepository;
import com.crubellati.pixgateway.security.ApiKeyScopeFilter;
import com.crubellati.pixgateway.security.JwtAuthenticationFilter;
import com.crubellati.pixgateway.security.RateLimitFilter;
import com.crubellati.pixgateway.security.RateLimiter;
import com.crubellati.pixgateway.security.AuthenticatedMerchant;
import com.crubellati.pixgateway.service.ApiKeyService;
import com.crubellati.pixgateway.web.RequestIdFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   AuthenticatedMerchant jwtService,
                                                   MerchantRepository merchantRepository,
                                                   ApiKeyService apiKeyService,
                                                   RateLimiter rateLimiter,
                                                   AppProperties properties,
                                                   ObjectMapper objectMapper,
                                                   @Value("${spring.h2.console.enabled:false}") boolean h2ConsoleEnabled) throws Exception {
        JwtAuthenticationFilter jwtFilter = new JwtAuthenticationFilter(jwtService, merchantRepository, apiKeyService);
        RequestIdFilter requestIdFilter = new RequestIdFilter();
        RateLimitFilter rateLimitFilter = new RateLimitFilter(rateLimiter, properties, objectMapper);
        ApiKeyScopeFilter apiKeyScopeFilter = new ApiKeyScopeFilter(objectMapper);

        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers.frameOptions(frame -> frame.sameOrigin()))
                .authorizeHttpRequests(auth -> {
                    auth.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                            .requestMatchers(
                                    "/api/v1/auth/register",
                                    "/api/v1/auth/login",
                                    "/api/v1/psp/webhooks",
                                    "/api/v1/demo/webhook-sink",
                                    "/api/v1/demo/webhook-sink/**").permitAll()
                            .requestMatchers("/", "/index.html", "/favicon.ico", "/assets/**").permitAll()
                            .requestMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus").permitAll()
                            .requestMatchers("/actuator/metrics", "/actuator/metrics/**").hasRole("ADMIN")
                            .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll();
                    if (h2ConsoleEnabled) {
                        // H2 console is a local/demo-only helper (disabled in the docker profile)
                        auth.requestMatchers("/h2-console/**").permitAll();
                    }
                    auth.requestMatchers("/api/**").authenticated()
                            .anyRequest().denyAll();
                })
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) ->
                                writeError(response, objectMapper, 401, "UNAUTHORIZED", "Authentication required", request.getRequestURI()))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                writeError(response, objectMapper, 403, "FORBIDDEN", "Access denied", request.getRequestURI())))
                .addFilterBefore(requestIdFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(jwtFilter, RequestIdFilter.class)
                .addFilterAfter(rateLimitFilter, JwtAuthenticationFilter.class)
                .addFilterAfter(apiKeyScopeFilter, RateLimitFilter.class);
        return http.build();
    }

    private static void writeError(HttpServletResponse response, ObjectMapper objectMapper,
                                   int status, String code, String message, String path) {
        try {
            response.setStatus(status);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("timestamp", Instant.now().toString());
            body.put("status", status);
            body.put("code", code);
            body.put("message", message);
            body.put("path", path);
            objectMapper.writeValue(response.getWriter(), body);
        } catch (Exception ignored) {
            // response already committed or client disconnected
        }
    }
}
