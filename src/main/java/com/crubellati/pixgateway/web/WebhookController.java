package com.crubellati.pixgateway.web;

import com.crubellati.pixgateway.common.PageResponse;
import com.crubellati.pixgateway.domain.DeliveryStatus;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.service.WebhookOpsService;
import com.crubellati.pixgateway.service.WebhookService;
import com.crubellati.pixgateway.web.dto.CreateSubscriptionRequest;
import com.crubellati.pixgateway.web.dto.DeliveryResponse;
import com.crubellati.pixgateway.web.dto.ReplayDeadLettersResponse;
import com.crubellati.pixgateway.web.dto.SubscriptionResponse;
import com.crubellati.pixgateway.web.dto.WebhookStatsResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/webhooks")
@Tag(name = "Webhooks", description = "Assinaturas de webhook, entregas, Dead Letter Queue e replay")
@SecurityRequirement(name = "bearerAuth")
public class WebhookController {

    private final WebhookService webhookService;
    private final WebhookOpsService webhookOpsService;

    public WebhookController(WebhookService webhookService, WebhookOpsService webhookOpsService) {
        this.webhookService = webhookService;
        this.webhookOpsService = webhookOpsService;
    }

    @PostMapping("/subscriptions")
    @Operation(summary = "Cria uma assinatura de webhook (retorna o secret HMAC somente na criação)")
    public ResponseEntity<SubscriptionResponse> createSubscription(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody CreateSubscriptionRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(webhookService.createSubscription(principal, request));
    }

    @GetMapping("/subscriptions")
    @Operation(summary = "Lista as assinaturas do merchant (sem o secret)")
    public List<SubscriptionResponse> listSubscriptions(@AuthenticationPrincipal AuthPrincipal principal) {
        return webhookService.listSubscriptions(principal);
    }

    @DeleteMapping("/subscriptions/{id}")
    @Operation(summary = "Desativa uma assinatura de webhook")
    public ResponseEntity<Void> deleteSubscription(@AuthenticationPrincipal AuthPrincipal principal, @PathVariable UUID id) {
        webhookService.deleteSubscription(principal, id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/subscriptions/{id}/rotate-secret")
    @Operation(summary = "Gera um novo secret HMAC para a assinatura (retornado em texto puro apenas nesta resposta)")
    public SubscriptionResponse rotateSecret(@AuthenticationPrincipal AuthPrincipal principal, @PathVariable UUID id) {
        return webhookService.rotateSecret(principal, id);
    }

    @GetMapping("/deliveries")
    @Operation(summary = "Lista entregas de webhook (PENDING, FAILED, DELIVERED, DEAD_LETTER)")
    public PageResponse<DeliveryResponse> listDeliveries(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(required = false) DeliveryStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return webhookService.listDeliveries(principal, status, page, size);
    }

    @PostMapping("/deliveries/{id}/replay")
    @Operation(summary = "Reexecuta uma entrega (inclusive DEAD_LETTER)")
    public ResponseEntity<DeliveryResponse> replay(@AuthenticationPrincipal AuthPrincipal principal, @PathVariable UUID id) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(webhookService.replayDelivery(principal, id));
    }

    @GetMapping("/deliveries/stats")
    @Operation(summary = "Estatísticas agregadas de entregas de webhook (por status e taxa de sucesso)")
    public WebhookStatsResponse deliveryStats(@AuthenticationPrincipal AuthPrincipal principal) {
        return webhookOpsService.stats(principal);
    }

    @PostMapping("/deliveries/replay-dead-letters")
    @Operation(summary = "Reenfileira em lote todas as entregas em DEAD_LETTER do merchant (admin: de todos)")
    public ResponseEntity<ReplayDeadLettersResponse> replayDeadLetters(@AuthenticationPrincipal AuthPrincipal principal) {
        int replayed = webhookOpsService.replayDeadLetters(principal);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(new ReplayDeadLettersResponse(replayed));
    }
}
