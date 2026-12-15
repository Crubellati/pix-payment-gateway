package com.crubellati.pixgateway.service;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;

/**
 * Builds a valid Pix "copia e cola" BR Code payload (EMV MPM + CRC16-CCITT).
 * Layout follows the Banco Central do Brasil Pix BR Code specification.
 */
@Component
public class PixPayloadBuilder {

    public String build(String pixKey, String merchantName, String merchantCity, String txid, long amountCents) {
        if (pixKey == null || pixKey.isBlank()) {
            throw new IllegalArgumentException("Pix key is required");
        }
        if (amountCents <= 0) {
            throw new IllegalArgumentException("Amount must be positive");
        }

        String merchantAccountInfo = field("00", "br.gov.bcb.pix")
                + field("01", truncate(sanitizeKey(pixKey), 77));

        String txidValue = txid == null ? "" : txid.replaceAll("[^A-Za-z0-9]", "");
        if (txidValue.isEmpty() || txidValue.equalsIgnoreCase("***")) {
            txidValue = "***";
        }

        StringBuilder payload = new StringBuilder();
        payload.append(field("00", "01"));
        payload.append(field("26", merchantAccountInfo));
        payload.append(field("52", "0000"));
        payload.append(field("53", "986"));
        payload.append(field("54", BigDecimal.valueOf(amountCents, 2).toPlainString()));
        payload.append(field("58", "BR"));
        payload.append(field("59", truncate(sanitizeUpper(merchantName, "LOJA"), 25)));
        payload.append(field("60", truncate(sanitizeUpper(merchantCity, "SAO PAULO"), 15)));
        payload.append(field("62", field("05", truncate(txidValue, 25))));
        payload.append("6304");
        payload.append(crc16Hex(payload.toString()));
        return payload.toString();
    }

    public static String field(String id, String value) {
        return id + String.format("%02d", value.length()) + value;
    }

    /** CRC16-CCITT-FALSE (poly 0x1021, init 0xFFFF), as required by the Pix BR Code spec. */
    public static String crc16Hex(String data) {
        int crc = 0xFFFF;
        for (byte b : data.getBytes(StandardCharsets.UTF_8)) {
            crc ^= (b & 0xFF) << 8;
            for (int i = 0; i < 8; i++) {
                if ((crc & 0x8000) != 0) {
                    crc = (crc << 1) ^ 0x1021;
                } else {
                    crc <<= 1;
                }
                crc &= 0xFFFF;
            }
        }
        return String.format("%04X", crc);
    }

    private static String sanitizeKey(String value) {
        return value.trim();
    }

    private static String sanitizeUpper(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .replaceAll("[^A-Za-z0-9 ]", " ")
                .replaceAll("\\s+", " ")
                .trim()
                .toUpperCase();
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
