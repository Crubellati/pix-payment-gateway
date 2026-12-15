package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.config.AppProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretCipherTest {

    private static AppProperties propertiesWithKey(String key) {
        AppProperties properties = new AppProperties();
        properties.getSecurity().setWebhookSecretKey(key);
        return properties;
    }

    @Test
    void encryptsAndDecryptsRoundTripWithoutExposingPlaintext() {
        SecretCipher cipher = new SecretCipher(propertiesWithKey("unit-test-webhook-secret-key-0123456789"));
        String plaintext = "whsec_abcdef0123456789abcdef0123456789";

        String encrypted = cipher.encrypt(plaintext);

        assertThat(encrypted).startsWith(SecretCipher.PREFIX).doesNotContain(plaintext);
        assertThat(cipher.isEncrypted(encrypted)).isTrue();
        assertThat(cipher.decrypt(encrypted)).isEqualTo(plaintext);
    }

    @Test
    void randomIvProducesDifferentCiphertextsForSamePlaintext() {
        SecretCipher cipher = new SecretCipher(propertiesWithKey("unit-test-webhook-secret-key-0123456789"));
        String plaintext = "whsec_same-secret";

        String first = cipher.encrypt(plaintext);
        String second = cipher.encrypt(plaintext);

        assertThat(first).isNotEqualTo(second);
        assertThat(cipher.decrypt(first)).isEqualTo(plaintext);
        assertThat(cipher.decrypt(second)).isEqualTo(plaintext);
    }

    @Test
    void tamperedCiphertextIsRejectedAndLegacyPlaintextPassesThrough() {
        SecretCipher cipher = new SecretCipher(propertiesWithKey("unit-test-webhook-secret-key-0123456789"));
        String encrypted = cipher.encrypt("whsec_tamper-me");
        char last = encrypted.charAt(encrypted.length() - 1);
        String tampered = encrypted.substring(0, encrypted.length() - 1) + (last == 'A' ? 'B' : 'A');

        assertThatThrownBy(() -> cipher.decrypt(tampered)).isInstanceOf(IllegalStateException.class);
        assertThat(cipher.decrypt("whsec_legacy_plaintext")).isEqualTo("whsec_legacy_plaintext");
        assertThat(cipher.isEncrypted("whsec_legacy_plaintext")).isFalse();
    }

    @Test
    void rejectsShortPassphrase() {
        assertThatThrownBy(() -> new SecretCipher(propertiesWithKey("too-short")))
                .isInstanceOf(IllegalStateException.class);
    }
}
