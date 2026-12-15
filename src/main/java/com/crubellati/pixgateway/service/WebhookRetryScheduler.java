package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.domain.DeliveryStatus;
import com.crubellati.pixgateway.domain.WebhookDelivery;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.crubellati.pixgateway.repository.WebhookDeliveryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;

/**
 * Delivery scheduler / retry loop: republishes FAILED deliveries whose backoff time has arrived
 * AND PENDING deliveries whose message was lost or whose previous worker died mid-attempt
 * (their nextAttemptAt is the claim visibility timeout). The delivery worker claims each delivery
 * with optimistic locking, so duplicate messages are harmless.
 */
@Component
public class WebhookRetryScheduler {

    private static final Logger log = LoggerFactory.getLogger(WebhookRetryScheduler.class);

    private final WebhookDeliveryRepository deliveryRepository;
    private final MessageBus messageBus;
    private final Clock clock;

    public WebhookRetryScheduler(WebhookDeliveryRepository deliveryRepository, MessageBus messageBus, Clock clock) {
        this.deliveryRepository = deliveryRepository;
        this.messageBus = messageBus;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.webhooks.retry-scheduler-interval-ms:1000}")
    public void republishDueDeliveries() {
        List<WebhookDelivery> due;
        try {
            due = deliveryRepository.findTop100ByStatusInAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(
                    List.of(DeliveryStatus.PENDING, DeliveryStatus.FAILED), clock.instant());
        } catch (Exception e) {
            log.warn("Retry scheduler poll failed (database unavailable?): {}", e.getMessage());
            return;
        }
        for (WebhookDelivery delivery : due) {
            try {
                messageBus.publish(QueueNames.WEBHOOK_DELIVERIES, delivery.getId().toString());
            } catch (Exception e) {
                log.warn("Retry scheduler could not publish delivery {}: {}", delivery.getId(), e.getMessage());
            }
        }
    }
}
