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
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Transactional outbox relay: claims a batch of pending outbox rows with
 * SELECT ... FOR UPDATE SKIP LOCKED (safe for multiple gateway instances), publishes them to
 * the "webhook.fanout" queue and marks them as processed in the same transaction.
 * Delivery to the broker is at-least-once; consumers are idempotent.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxEventRepository outboxEventRepository;
    private final MessageBus messageBus;
    private final TransactionTemplate transactionTemplate;
    private final AppProperties properties;
    private final java.time.Clock clock;

    public OutboxPublisher(OutboxEventRepository outboxEventRepository,
                           MessageBus messageBus,
                           TransactionTemplate transactionTemplate,
                           AppProperties properties,
                           java.time.Clock clock) {
        this.outboxEventRepository = outboxEventRepository;
        this.messageBus = messageBus;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:500}")
    public void publishPendingEvents() {
        try {
            Integer published = transactionTemplate.execute(status -> publishBatch());
            if (published != null && published > 0) {
                log.debug("Outbox: {} event(s) published", published);
            }
        } catch (Exception e) {
            // A failed cycle rolls back the batch; rows stay pending and are retried on the next poll.
            log.error("Outbox publishing cycle failed (will retry): {}", e.getMessage());
        }
    }

    private Integer publishBatch() {
        List<OutboxEvent> pending = outboxEventRepository.findPendingForUpdate(properties.getOutbox().getBatchSize());
        int published = 0;
        for (OutboxEvent event : pending) {
            messageBus.publish(QueueNames.WEBHOOK_FANOUT, event.getId().toString());
            event.markPublished(clock.instant());
            outboxEventRepository.save(event);
            published++;
        }
        return published;
    }
}
