package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.domain.Merchant;
import com.crubellati.pixgateway.domain.Role;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthenticatedMerchantTest {

    private static final String SECRET = "unit-test-jwt-secret-must-be-at-least-32-bytes-long-0123456789";

    private AppProperties properties() {
        AppProperties properties = new AppProperties();
        properties.getJwt().setSecret(SECRET);
        properties.getJwt().setExpiration(Duration.ofHours(1));
        return properties;
    }

    private Merchant merchant() {
        return Merchant.create("Loja", "loja@exemplo.com", "hash", Role.MERCHANT, "loja@exemplo.com", Instant.now());
    }

    @Test
    void generatesHs256TokenWithMerchantClaimsThatCanBeParsedBack() {
        AuthenticatedMerchant jwt = new AuthenticatedMerchant(properties());
        Merchant merchant = merchant();

        AuthenticatedMerchant.GeneratedToken generated = jwt.generate(merchant);

        assertThat(generated.token()).isNotBlank();
        assertThat(generated.expiresInSeconds()).isEqualTo(3600);
        String headerJson = new String(Base64.getUrlDecoder().decode(generated.token().split("\\.")[0]), StandardCharsets.UTF_8);
        assertThat(headerJson).contains("\"alg\":\"HS256\"");

        Optional<AuthenticatedMerchant.JwtClaims> parsed = jwt.parse(generated.token());
        assertThat(parsed).isPresent();
        assertThat(parsed.get().merchantId()).isEqualTo(merchant.getId());
        assertThat(parsed.get().email()).isEqualTo("loja@exemplo.com");
        assertThat(parsed.get().name()).isEqualTo("Loja");
        assertThat(parsed.get().role()).isEqualTo("MERCHANT");
    }

    @Test
    void rejectsTamperedMalformedAndExpiredTokens() {
        AuthenticatedMerchant jwt = new AuthenticatedMerchant(properties());
        String token = jwt.generate(merchant()).token();
        char last = token.charAt(token.length() - 1);
        String tampered = token.substring(0, token.length() - 1) + (last == 'A' ? 'B' : 'A');

        assertThat(jwt.parse(tampered)).isEmpty();
        assertThat(jwt.parse("not-a-jwt")).isEmpty();
        assertThat(jwt.parse("")).isEmpty();

        AppProperties expiredProps = properties();
        expiredProps.getJwt().setExpiration(Duration.ofSeconds(-5));
        AuthenticatedMerchant expiredJwt = new AuthenticatedMerchant(expiredProps);
        assertThat(expiredJwt.parse(expiredJwt.generate(merchant()).token())).isEmpty();
    }

    @Test
    void rejectsTokensSignedWithADifferentKey() {
        AppProperties otherProps = properties();
        otherProps.getJwt().setSecret("another-unit-test-jwt-secret-at-least-32-bytes-long-9876543210");
        String otherToken = new AuthenticatedMerchant(otherProps).generate(merchant()).token();

        assertThat(new AuthenticatedMerchant(properties()).parse(otherToken)).isEmpty();
    }

    @Test
    void rejectsSecretShorterThan32Bytes() {
        AppProperties weak = new AppProperties();
        weak.getJwt().setSecret("too-short-secret");
        assertThatThrownBy(() -> new AuthenticatedMerchant(weak)).isInstanceOf(IllegalStateException.class);
    }
}
