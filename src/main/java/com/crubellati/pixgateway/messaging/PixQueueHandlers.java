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
        try {
            pspWebhookProcessor.process(payload);
        } catch (Exception e) {
            log.error("Failed to process PSP webhook message: {}", e.getMessage(), e);
        }
    }

    public void handleWebhookFanout(String payload) {
        try {
            webhookFanoutService.fanout(UUID.fromString(payload));
        } catch (Exception e) {
            log.error("Failed to fan out outbox event {}: {}", payload, e.getMessage(), e);
        }
    }

    public void handleWebhookDelivery(String payload) {
        try {
            webhookDeliveryService.attemptDelivery(UUID.fromString(payload));
        } catch (Exception e) {
            log.error("Failed to attempt webhook delivery {}: {}", payload, e.getMessage(), e);
        }
    }

    public void handleDeadLetter(String payload) {
        log.error("DEAD LETTER received on queue {}: {}", QueueNames.WEBHOOK_DLQ, payload);
    }
}
