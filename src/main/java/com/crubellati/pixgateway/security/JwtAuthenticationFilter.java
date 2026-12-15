package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.repository.MerchantRepository;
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

/**
 * Stateless JWT authentication filter. Not a @Component on purpose (instantiated by SecurityConfig)
 * to avoid double servlet registration.
 */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String SSE_PATH = "/api/v1/events";

    private final AuthenticatedMerchant jwtService;
    private final MerchantRepository merchantRepository;

    public JwtAuthenticationFilter(AuthenticatedMerchant jwtService, MerchantRepository merchantRepository) {
        this.jwtService = jwtService;
        this.merchantRepository = merchantRepository;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            String token = resolveToken(request);
            if (token != null) {
                jwtService.parse(token)
                        .flatMap(claims -> merchantRepository.findById(claims.merchantId()))
                        .ifPresent(merchant -> {
                            AuthPrincipal principal = new AuthPrincipal(
                                    merchant.getId(), merchant.getEmail(), merchant.getName(), merchant.getRole());
                            var authentication = new UsernamePasswordAuthenticationToken(
                                    principal, null,
                                    List.of(new SimpleGrantedAuthority("ROLE_" + merchant.getRole().name())));
                            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                            SecurityContextHolder.getContext().setAuthentication(authentication);
                        });
            }
        }
        filterChain.doFilter(request, response);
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
