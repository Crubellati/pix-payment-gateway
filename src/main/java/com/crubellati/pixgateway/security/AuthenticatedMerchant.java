package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.domain.Merchant;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

@Service
public class AuthenticatedMerchant {

    private final SecretKey key;
    private final Duration expiration;

    public AuthenticatedMerchant(AppProperties properties) {
        byte[] secretBytes = properties.getJwt().getSecret().getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < 32) {
            throw new IllegalStateException("app.jwt.secret must be at least 32 bytes long");
        }
        this.key = Keys.hmacShaKeyFor(secretBytes);
        this.expiration = properties.getJwt().getExpiration();
    }

    public GeneratedToken generate(Merchant merchant) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(expiration);
        String token = Jwts.builder()
                .subject(merchant.getId().toString())
                .claim("email", merchant.getEmail())
                .claim("name", merchant.getName())
                .claim("role", merchant.getRole().name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        return new GeneratedToken(token, expiration.toSeconds(), expiresAt);
    }

    public Optional<JwtClaims> parse(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            return Optional.of(new JwtClaims(
                    UUID.fromString(claims.getSubject()),
                    claims.get("email", String.class),
                    claims.get("name", String.class),
                    claims.get("role", String.class)));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public record GeneratedToken(String token, long expiresInSeconds, Instant expiresAt) {
    }

    public record JwtClaims(UUID merchantId, String email, String name, String role) {
    }
}
