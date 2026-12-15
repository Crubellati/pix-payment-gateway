package com.crubellati.pixgateway.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HmacUtilsTest {

    @Test
    void computesKnownHmacSha256Vector() {
        String hmac = HmacUtils.hmacSha256Hex("key", "The quick brown fox jumps over the lazy dog");
        assertThat(hmac).isEqualTo("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8");
    }

    @Test
    void computesSha256Hex() {
        assertThat(HmacUtils.sha256Hex("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void verifiesSha256PrefixedHeader() {
        String secret = "unit-test-hmac-secret";
        String data = "1700000000.{\"hello\":\"world\"}";
        String header = "sha256=" + HmacUtils.hmacSha256Hex(secret, data);

        assertThat(HmacUtils.verifySha256Header(secret, data, header)).isTrue();
        assertThat(HmacUtils.verifySha256Header(secret, data + "tampered", header)).isFalse();
        assertThat(HmacUtils.verifySha256Header("other-secret", data, header)).isFalse();
        assertThat(HmacUtils.verifySha256Header(secret, data, "sha256=not-hex")).isFalse();
        assertThat(HmacUtils.verifySha256Header(secret, data, null)).isFalse();
    }

    @Test
    void randomHexHasRequestedLength() {
        assertThat(HmacUtils.randomHex(16)).hasSize(32).matches("[0-9a-f]+");
    }
}
