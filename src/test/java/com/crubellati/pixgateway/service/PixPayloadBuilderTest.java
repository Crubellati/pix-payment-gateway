package com.crubellati.pixgateway.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PixPayloadBuilderTest {

    private final PixPayloadBuilder builder = new PixPayloadBuilder();

    @Test
    void crc16MatchesKnownVector() {
        assertThat(PixPayloadBuilder.crc16Hex("123456789")).isEqualTo("29B1");
    }

    @Test
    void buildsValidBrCodePayloadWithCrc() {
        String payload = builder.build("loja@exemplo.com.br", "Loja do João", "São Paulo", "TX123ABC", 12345L);

        assertThat(payload).startsWith("000201");
        assertThat(payload).contains("0014br.gov.bcb.pix");
        assertThat(payload).contains("0119loja@exemplo.com.br");
        assertThat(payload).contains("52040000");
        assertThat(payload).contains("5303986");
        assertThat(payload).contains("5406123.45");
        assertThat(payload).contains("5802BR");
        assertThat(payload).contains("5912LOJA DO JOAO");
        assertThat(payload).contains("6009SAO PAULO");
        assertThat(payload).contains("62120508TX123ABC");
        assertThat(payload).endsWith("6304" + PixPayloadBuilder.crc16Hex(payload.substring(0, payload.length() - 4)));
    }

    @Test
    void usesFallbacksForBlankNameCityAndMissingTxid() {
        String payload = builder.build("chave@exemplo.com", "   ", null, null, 100L);

        assertThat(payload).contains("5904LOJA");
        assertThat(payload).contains("6009SAO PAULO");
        assertThat(payload).contains("62070503***");
        assertThat(payload).contains("5404" + "1.00");
        String expectedCrc = PixPayloadBuilder.crc16Hex(payload.substring(0, payload.length() - 4));
        assertThat(payload).endsWith(expectedCrc);
    }

    @Test
    void rejectsInvalidArguments() {
        assertThatThrownBy(() -> builder.build("", "Loja", "Cidade", "TX", 100L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.build("chave", "Loja", "Cidade", "TX", 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
