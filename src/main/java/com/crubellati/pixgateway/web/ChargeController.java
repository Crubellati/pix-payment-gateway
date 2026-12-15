package com.crubellati.pixgateway.web;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.PageResponse;
import com.crubellati.pixgateway.domain.ChargeStatus;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.service.ChargeService;
import com.crubellati.pixgateway.service.IdempotencyService;
import com.crubellati.pixgateway.service.QrCodeService;
import com.crubellati.pixgateway.web.dto.ChargeResponse;
import com.crubellati.pixgateway.web.dto.CreateChargeRequest;
import com.crubellati.pixgateway.web.dto.RefundRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/charges")
@Tag(name = "Charges", description = "Cobranças Pix: criação idempotente, consulta, QR Code e reembolso total/parcial")
@SecurityRequirement(name = "bearerAuth")
public class ChargeController {

    private final ChargeService chargeService;
    private final IdempotencyService idempotencyService;
    private final QrCodeService qrCodeService;
    private final ObjectMapper objectMapper;

    public ChargeController(ChargeService chargeService,
                            IdempotencyService idempotencyService,
                            QrCodeService qrCodeService,
                            ObjectMapper objectMapper) {
        this.chargeService = chargeService;
        this.idempotencyService = idempotencyService;
        this.qrCodeService = qrCodeService;
        this.objectMapper = objectMapper;
    }

    @PostMapping
    @Operation(summary = "Cria uma cobrança Pix (exige header Idempotency-Key)")
    public ResponseEntity<ChargeResponse> create(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Parameter(description = "Chave de idempotência (8 a 128 caracteres)")
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateChargeRequest request) {
        String fingerprint = "POST /api/v1/charges|" + toJson(request);
        IdempotencyService.IdempotentResult<ChargeResponse> outcome = idempotencyService.execute(
                principal.merchantId(), idempotencyKey, fingerprint, ChargeResponse.class,
                () -> new IdempotencyService.ApiResult<>(HttpStatus.CREATED, chargeService.createCharge(principal, request)));
        return ResponseEntity.status(outcome.status())
                .header("Idempotent-Replayed", String.valueOf(outcome.replayed()))
                .body(outcome.body());
    }

    @GetMapping("/{txid}")
    @Operation(summary = "Consulta uma cobrança pelo txid")
    public ChargeResponse get(@AuthenticationPrincipal AuthPrincipal principal, @PathVariable String txid) {
        return chargeService.getCharge(principal, txid);
    }

    @GetMapping("/{txid}/qrcode")
    @Operation(summary = "Retorna a imagem PNG do QR Code Pix copia e cola da cobrança")
    @ApiResponse(responseCode = "200", description = "PNG do QR Code", content = @Content(mediaType = MediaType.IMAGE_PNG_VALUE))
    public ResponseEntity<byte[]> qrCode(@AuthenticationPrincipal AuthPrincipal principal,
                                         @PathVariable String txid,
                                         @RequestParam(defaultValue = "320") int size) {
        if (size < QrCodeService.MIN_SIZE || size > QrCodeService.MAX_SIZE) {
            throw ApiException.badRequest("INVALID_QR_SIZE",
                    "size must be between " + QrCodeService.MIN_SIZE + " and " + QrCodeService.MAX_SIZE);
        }
        ChargeResponse charge = chargeService.getCharge(principal, txid);
        byte[] png = qrCodeService.generatePng(charge.pixCopiaECola(), size);
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300")
                .body(png);
    }

    @GetMapping
    @Operation(summary = "Lista cobranças do merchant autenticado (admin vê todas)")
    public PageResponse<ChargeResponse> list(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(required = false) ChargeStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return chargeService.listCharges(principal, status, page, size);
    }

    @PostMapping("/{txid}/refund")
    @Operation(summary = "Reembolsa uma cobrança PAID/PARTIALLY_REFUNDED, total (sem body) ou parcial (body com amountCents) — exige header Idempotency-Key")
    public ResponseEntity<ChargeResponse> refund(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String txid,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) RefundRequest request) {
        Long requestedAmount = request == null ? null : request.amountCents();
        String amountFingerprint = requestedAmount == null ? "FULL" : String.valueOf(requestedAmount);
        String fingerprint = "POST /api/v1/charges/" + txid + "/refund|" + amountFingerprint;
        IdempotencyService.IdempotentResult<ChargeResponse> outcome = idempotencyService.execute(
                principal.merchantId(), idempotencyKey, fingerprint, ChargeResponse.class,
                () -> new IdempotencyService.ApiResult<>(HttpStatus.OK, chargeService.refund(principal, txid, requestedAmount)));
        return ResponseEntity.status(outcome.status())
                .header("Idempotent-Replayed", String.valueOf(outcome.replayed()))
                .body(outcome.body());
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw ApiException.badRequest("INVALID_REQUEST", "Unable to serialize request");
        }
    }
}
