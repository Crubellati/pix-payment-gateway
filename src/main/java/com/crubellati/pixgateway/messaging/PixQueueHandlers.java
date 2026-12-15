package com.crubellati.pixgateway.messaging;

import com.crubellati.pixgateway.service.PspWebhookProcessor;
import com.crubellati.pixgateway.service.WebhookDeliveryService;
import com.crubellati.pixgateway.service.WebhookFanoutService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Queue entry points shared by the local in-process bus and RabbitMQ listeners.
 * Exceptions are intentionally propagated: with RabbitMQ, the listener retry policy retries and then
 * routes exhausted messages to the dead-letter queue (webhook.dlq). The local bus logs the failure.
 */
@Component
public class PixQueueHandlers {

    private static final Logger log = LoggerFactory.getLogger(PixQueueHandlers.class);

    private final PspWebhookProcessor pspWebhookProcessor;
    private final WebhookFanoutService webhookFanoutService;
    private final WebhookDeliveryService webhookDeliveryService;

    public PixQueueHandlers(PspWebhookProcessor pspWebhookProcessor,
                            WebhookFanoutService webhookFanoutService,
                            WebhookDeliveryService webhookDeliveryService) {
        this.pspWebhookProcessor = pspWebhookProcessor;
        this.webhookFanoutService = webhookFanoutService;
        this.webhookDeliveryService = webhookDeliveryService;
    }

    public void handlePspWebhook(String payload) {
        pspWebhookProcessor.process(payload);
    }

    public void handleWebhookFanout(String payload) {
        webhookFanoutService.fanout(UUID.fromString(payload));
    }

    public void handleWebhookDelivery(String payload) {
        webhookDeliveryService.attemptDelivery(UUID.fromString(payload));
    }

    public void handleDeadLetter(String payload) {
        log.error("DEAD LETTER received on queue {}: {}", QueueNames.WEBHOOK_DLQ, payload);
    }
}
