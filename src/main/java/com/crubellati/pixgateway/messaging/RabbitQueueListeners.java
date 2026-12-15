package com.crubellati.pixgateway.messaging;

import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.messaging.mode", havingValue = "rabbit")
public class RabbitQueueListeners {

    private final PixQueueHandlers handlers;

    public RabbitQueueListeners(PixQueueHandlers handlers) {
        this.handlers = handlers;
    }

    @RabbitListener(queues = QueueNames.PSP_WEBHOOKS)
    public void onPspWebhook(String payload) {
        handlers.handlePspWebhook(payload);
    }

    @RabbitListener(queues = QueueNames.WEBHOOK_FANOUT)
    public void onWebhookFanout(String payload) {
        handlers.handleWebhookFanout(payload);
    }

    @RabbitListener(queues = QueueNames.WEBHOOK_DELIVERIES)
    public void onWebhookDelivery(String payload) {
        handlers.handleWebhookDelivery(payload);
    }

    @RabbitListener(queues = QueueNames.WEBHOOK_DLQ)
    public void onDeadLetter(String payload) {
        handlers.handleDeadLetter(payload);
    }
}
