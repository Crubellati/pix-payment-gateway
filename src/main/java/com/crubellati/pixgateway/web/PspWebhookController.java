package com.crubellati.pixgateway.web;

import com.crubellati.pixgateway.service.PspWebhookService;
import com.crubellati.pixgateway.web.dto.PspWebhookAck;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/psp")
@Tag(name = "PSP Webhooks", description = "Receptor de webhooks do PSP (autenticado por assinatura HMAC, não por JWT)")
@SecurityRequirements
public class PspWebhookController {

    private final PspWebhookService pspWebhookService;

    public PspWebhookController(PspWebhookService pspWebhookService) {
        this.pspWebhookService = pspWebhookService;
    }

    @PostMapping("/webhooks")
    @Operation(summary = "Recebe um webhook assinado do PSP e enfileira para processamento assíncrono (202 Accepted)")
    public ResponseEntity<PspWebhookAck> receive(
            @RequestHeader(value = "X-PSP-Signature", required = false) String signature,
            @RequestHeader(value = "X-PSP-Timestamp", required = false) String timestamp,
            @RequestBody String rawBody) {
        String eventId = pspWebhookService.receive(rawBody, signature, timestamp);
        return ResponseEntity.accepted().body(new PspWebhookAck("ACCEPTED", eventId));
    }
}
