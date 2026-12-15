package com.crubellati.pixgateway.messaging;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(name = "app.messaging.mode", havingValue = "local", matchIfMissing = true)
public class LocalMessagingConfig {

    @Bean(destroyMethod = "shutdown")
    public LocalMessageBus localMessageBus() {
        return new LocalMessageBus();
    }

    @Bean
    public LocalQueueRegistration localQueueRegistration(LocalMessageBus bus, PixQueueHandlers handlers) {
        return new LocalQueueRegistration(bus, handlers);
    }

    public static class LocalQueueRegistration {

        public LocalQueueRegistration(LocalMessageBus bus, PixQueueHandlers handlers) {
            bus.register(QueueNames.PSP_WEBHOOKS, handlers::handlePspWebhook);
            bus.register(QueueNames.WEBHOOK_FANOUT, handlers::handleWebhookFanout);
            bus.register(QueueNames.WEBHOOK_DELIVERIES, handlers::handleWebhookDelivery);
            bus.register(QueueNames.WEBHOOK_DLQ, handlers::handleDeadLetter);
        }
    }
}
