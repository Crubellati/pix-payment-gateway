package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.domain.OutboxEvent;
import com.crubellati.pixgateway.domain.WebhookDelivery;
import com.crubellati.pixgateway.domain.WebhookSubscription;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.crubellati.pixgateway.repository.OutboxEventRepository;
import com.crubellati.pixgateway.repository.WebhookDeliveryRepository;
import com.crubellati.pixgateway.repository.WebhookSubscriptionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Consumes "webhook.fanout" queue messages: for each active subscription of the merchant
 * (matching the event type) it creates a WebhookDelivery row (idempotent by event_id + subscription_id)
 * and publishes the delivery id to the delivery queue. Also pushes the event to SSE clients.
 */
@Service
public class WebhookFanoutService {

    private static final Logger log = LoggerFactory.getLogger(WebhookFanoutService.class);

    private final OutboxEventRepository outboxEventRepository;
    private final WebhookSubscriptionRepository subscriptionRepository;
    private final WebhookDeliveryRepository deliveryRepository;
    private final MessageBus messageBus;
    private final ChargeEventBroadcaster broadcaster;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final AppProperties properties;
    private final Clock clock;

    public WebhookFanoutService(OutboxEventRepository outboxEventRepository,
                                WebhookSubscriptionRepository subscriptionRepository,
                                WebhookDeliveryRepository deliveryRepository,
                                MessageBus messageBus,
                                ChargeEventBroadcaster broadcaster,
                                ObjectMapper objectMapper,
                                TransactionTemplate transactionTemplate,
                                AppProperties properties,
                                Clock clock) {
        this.outboxEventRepository = outboxEventRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.deliveryRepository = deliveryRepository;
        this.messageBus = messageBus;
        this.broadcaster = broadcaster;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.clock = clock;
    }

    public void fanout(UUID outboxEventId) {
        OutboxEvent event = outboxEventRepository.findById(outboxEventId).orElse(null);
        if (event == null) {
            log.warn("Outbox event {} not found", outboxEventId);
            return;
        }
        UUID eventId;
        try {
            JsonNode root = objectMapper.readTree(event.getPayload());
            eventId = UUID.fromString(root.get("id").asText());
        } catch (Exception e) {
            log.error("Outbox event {} has an invalid payload: {}", outboxEventId, e.getMessage());
            return;
        }

        List<UUID> createdDeliveryIds = transactionTemplate.execute(status -> {
            List<UUID> created = new ArrayList<>();
            List<WebhookSubscription> subscriptions = subscriptionRepository.findByMerchantIdAndActiveTrue(event.getMerchantId());
            for (WebhookSubscription subscription : subscriptions) {
                if (!subscription.subscribesTo(event.getEventType())) {
                    continue;
                }
                if (deliveryRepository.existsByEventIdAndSubscriptionId(eventId, subscription.getId())) {
                    continue;
                }
                WebhookDelivery delivery = WebhookDelivery.create(
                        subscription.getId(), event.getMerchantId(), eventId, event.getEventType(),
                        event.getPayload(), properties.getWebhooks().getMaxAttempts(), clock.instant());
                deliveryRepository.saveAndFlush(delivery);
                created.add(delivery.getId());
            }
            return created;
        });

        broadcaster.broadcast(event.getMerchantId(), event.getEventType(), event.getPayload());

        if (createdDeliveryIds != null && !createdDeliveryIds.isEmpty()) {
            log.info("Outbox event {} ({}): {} webhook delivery(ies) created for merchant {}",
                    outboxEventId, event.getEventType(), createdDeliveryIds.size(), event.getMerchantId());
            for (UUID deliveryId : createdDeliveryIds) {
                messageBus.publish(QueueNames.WEBHOOK_DELIVERIES, deliveryId.toString());
            }
        }
    }
}
