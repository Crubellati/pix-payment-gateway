package com.crubellati.pixgateway.service;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.Result;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QrCodeServiceTest {

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

    private final QrCodeService service = new QrCodeService();
    private final PixPayloadBuilder pixPayloadBuilder = new PixPayloadBuilder();

    private String decode(byte[] png) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        assertThat(image).isNotNull();
        BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(new BufferedImageLuminanceSource(image)));
        MultiFormatReader reader = new MultiFormatReader();
        Result result = reader.decode(bitmap, Map.of(
                DecodeHintType.TRY_HARDER, Boolean.TRUE,
                DecodeHintType.CHARACTER_SET, "UTF-8"));
        return result.getText();
    }

    @Test
    void generatesDecodablePngForRealPixBrCodePayload() throws Exception {
        String payload = pixPayloadBuilder.build("loja@exemplo.com.br", "Loja do João", "São Paulo", "TXQR123", 12345L);

        byte[] png = service.generatePng(payload, 320);

        assertThat(png).startsWith(PNG_SIGNATURE);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        assertThat(image.getWidth()).isEqualTo(320);
        assertThat(image.getHeight()).isEqualTo(320);
        assertThat(decode(png)).isEqualTo(payload);
    }

    @Test
    void respectsMinimumAndMaximumAllowedSizes() throws Exception {
        byte[] minPng = service.generatePng("000201pix-min-size", QrCodeService.MIN_SIZE);
        byte[] maxPng = service.generatePng("000201pix-max-size", QrCodeService.MAX_SIZE);

        assertThat(decode(minPng)).isEqualTo("000201pix-min-size");
        assertThat(decode(maxPng)).isEqualTo("000201pix-max-size");
        assertThat(ImageIO.read(new ByteArrayInputStream(maxPng)).getWidth()).isEqualTo(QrCodeService.MAX_SIZE);
    }

    @Test
    void rejectsBlankContentAndOutOfRangeSizes() {
        assertThatThrownBy(() -> service.generatePng(null, 256)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.generatePng("   ", 256)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.generatePng("payload", QrCodeService.MIN_SIZE - 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.generatePng("payload", QrCodeService.MAX_SIZE + 1)).isInstanceOf(IllegalArgumentException.class);
    }
}
