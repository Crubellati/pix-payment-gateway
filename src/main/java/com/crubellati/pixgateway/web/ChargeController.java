package com.crubellati.pixgateway.web;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.PageResponse;
import com.crubellati.pixgateway.domain.ChargeStatus;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.service.ChargeService;
import com.crubellati.pixgateway.service.IdempotencyService;
import com.crubellati.pixgateway.web.dto.ChargeResponse;
import com.crubellati.pixgateway.web.dto.CreateChargeRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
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
@Tag(name = "Charges", description = "Cobranças Pix: criação idempotente, consulta e reembolso")
@SecurityRequirement(name = "bearerAuth")
public class ChargeController {

    private final ChargeService chargeService;
    private final IdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;

    public ChargeController(ChargeService chargeService, IdempotencyService idempotencyService, ObjectMapper objectMapper) {
        this.chargeService = chargeService;
        this.idempotencyService = idempotencyService;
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
    @Operation(summary = "Reembolsa uma cobrança PAID (exige header Idempotency-Key)")
    public ResponseEntity<ChargeResponse> refund(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String txid,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        String fingerprint = "POST /api/v1/charges/" + txid + "/refund";
        IdempotencyService.IdempotentResult<ChargeResponse> outcome = idempotencyService.execute(
                principal.merchantId(), idempotencyKey, fingerprint, ChargeResponse.class,
                () -> new IdempotencyService.ApiResult<>(HttpStatus.OK, chargeService.refund(principal, txid)));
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
