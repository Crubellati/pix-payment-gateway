package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.domain.OutboxEvent;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.crubellati.pixgateway.repository.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;

/**
 * Transactional outbox relay: polls pending outbox rows and publishes them to the
 * "webhook.fanout" queue. Delivery to the broker is at-least-once; consumers are idempotent.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxEventRepository outboxEventRepository;
    private final MessageBus messageBus;
    private final AppProperties properties;
    private final Clock clock;

    public OutboxPublisher(OutboxEventRepository outboxEventRepository, MessageBus messageBus,
                           AppProperties properties, Clock clock) {
        this.outboxEventRepository = outboxEventRepository;
        this.messageBus = messageBus;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:500}")
    public void publishPendingEvents() {
        List<OutboxEvent> pending;
        try {
            pending = outboxEventRepository.findByProcessedAtIsNullOrderByCreatedAtAsc();
        } catch (Exception e) {
            log.warn("Outbox poll failed (database unavailable?): {}", e.getMessage());
            return;
        }
        int published = 0;
        for (OutboxEvent event : pending) {
            if (published >= properties.getOutbox().getBatchSize()) {
                break;
            }
            try {
                messageBus.publish(QueueNames.WEBHOOK_FANOUT, event.getId().toString());
                event.markPublished(clock.instant());
                outboxEventRepository.save(event);
                published++;
            } catch (Exception e) {
                log.error("Failed to publish outbox event {} (will retry): {}", event.getId(), e.getMessage());
                try {
                    event.registerFailedAttempt();
                    outboxEventRepository.save(event);
                } catch (Exception ignored) {
                    // database unavailable; the visibility timeout/next poll will pick it up again
                }
                break;
            }
        }
        if (published > 0) {
            log.debug("Outbox: {} event(s) published", published);
        }
    }
}
