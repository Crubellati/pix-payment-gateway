package com.crubellati.pixgateway.web;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.domain.ChargeStatus;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.service.ChargeService;
import com.crubellati.pixgateway.service.DemoWebhookSink;
import com.crubellati.pixgateway.service.PspWebhookPayload;
import com.crubellati.pixgateway.service.PspWebhookService;
import com.crubellati.pixgateway.web.dto.ChargeResponse;
import com.crubellati.pixgateway.web.dto.SimulatePaymentResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Demo helpers (enabled by default in the demo profile, disable with app.demo.enabled=false):
 *  - simulates the PSP confirming a Pix payment by sending a properly HMAC-signed webhook
 *  - hosts a local webhook sink so the whole retry/DLQ flow can be demonstrated without external services
 */
@RestController
@RequestMapping("/api/v1/demo")
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true", matchIfMissing = true)
@Tag(name = "Demo", description = "Simulador do PSP e sink de webhook para demonstração")
public class DemoController {

    private final ChargeService chargeService;
    private final PspWebhookService pspWebhookService;
    private final DemoWebhookSink webhookSink;
    private final ObjectMapper objectMapper;
    private final AppProperties properties;
    private final Clock clock;

    public DemoController(ChargeService chargeService,
                          PspWebhookService pspWebhookService,
                          DemoWebhookSink webhookSink,
                          ObjectMapper objectMapper,
                          AppProperties properties,
                          Clock clock) {
        this.chargeService = chargeService;
        this.pspWebhookService = pspWebhookService;
        this.webhookSink = webhookSink;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.clock = clock;
    }

    @PostMapping("/psp/{txid}/pay")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Simula o PSP confirmando o pagamento: gera webhook HMAC assinado para /api/v1/psp/webhooks")
    public ResponseEntity<SimulatePaymentResponse> simulatePspPayment(@AuthenticationPrincipal AuthPrincipal principal,
                                                                      @PathVariable String txid) {
        ChargeResponse charge = chargeService.getCharge(principal, txid);
        if (charge.status() != ChargeStatus.PENDING) {
            throw ApiException.conflict("CHARGE_NOT_PAYABLE",
                    "Only PENDING charges can be paid (current status: " + charge.status() + ")");
        }
        String eventId = UUID.randomUUID().toString();
        String endToEndId = "E" + UUID.randomUUID().toString().replace("-", "").toUpperCase();
        PspWebhookPayload payload = new PspWebhookPayload(
                eventId, "pix.payment.confirmed", charge.txid(), endToEndId, charge.amountCents(), clock.instant());
        String rawBody;
        try {
            rawBody = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialize PSP webhook payload", e);
        }
        String timestamp = String.valueOf(clock.instant().getEpochSecond());
        String signature = "sha256=" + HmacUtils.hmacSha256Hex(
                properties.getPsp().getWebhookSecret(), timestamp + "." + rawBody);
        pspWebhookService.receive(rawBody, signature, timestamp);
        return ResponseEntity.accepted().body(new SimulatePaymentResponse("ACCEPTED", eventId, charge.txid()));
    }

    @PostMapping("/webhook-sink")
    @SecurityRequirements
    @Operation(summary = "Sink local que recebe os webhooks assinados (sempre responde 200)")
    public Map<String, Object> receiveWebhook(@RequestHeader(value = "X-Pix-Event", required = false) String event,
                                              @RequestHeader(value = "X-Pix-Signature", required = false) String signature,
                                              @RequestHeader(value = "X-Pix-Timestamp", required = false) String timestamp,
                                              @RequestHeader(value = "X-Pix-Delivery", required = false) String deliveryId,
                                              @RequestBody(required = false) String rawBody) {
        int total = webhookSink.record(event, signature, timestamp, deliveryId, rawBody);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("received", true);
        response.put("total", total);
        return response;
    }

    @GetMapping("/webhook-sink/events")
    @SecurityRequirements
    @Operation(summary = "Últimos webhooks recebidos pelo sink de demonstração")
    public List<Map<String, Object>> receivedWebhooks() {
        return webhookSink.recent();
    }
}
