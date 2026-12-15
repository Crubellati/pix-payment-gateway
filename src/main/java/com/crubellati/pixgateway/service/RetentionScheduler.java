package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.repository.IdempotencyRecordRepository;
import com.crubellati.pixgateway.repository.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;

/**
 * Housekeeping job: removes expired idempotency keys and processed outbox rows older than the retention window.
 * Keeps the idempotency and outbox tables bounded in long-running environments.
 */
@Component
public class RetentionScheduler {

    private static final Logger log = LoggerFactory.getLogger(RetentionScheduler.class);

    private final IdempotencyRecordRepository idempotencyRecordRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final AppProperties properties;
    private final Clock clock;

    public RetentionScheduler(IdempotencyRecordRepository idempotencyRecordRepository,
                              OutboxEventRepository outboxEventRepository,
                              AppProperties properties,
                              Clock clock) {
        this.idempotencyRecordRepository = idempotencyRecordRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.retention.interval-ms:3600000}",
            initialDelayString = "${app.retention.interval-ms:3600000}")
    public void scheduledCleanup() {
        if (!properties.getRetention().isEnabled()) {
            return;
        }
        try {
            runCleanup();
        } catch (Exception e) {
            log.warn("Retention cleanup failed (will retry on next cycle): {}", e.getMessage());
        }
    }

    public CleanupResult runCleanup() {
        Instant now = clock.instant();
        Instant outboxCutoff = now.minus(properties.getRetention().getProcessedOutboxRetention());
        int expiredKeys = idempotencyRecordRepository.deleteExpired(now);
        int processedOutbox = outboxEventRepository.deleteProcessedBefore(outboxCutoff);
        if (expiredKeys > 0 || processedOutbox > 0) {
            log.info("Retention cleanup removed {} expired idempotency key(s) and {} processed outbox event(s)",
                    expiredKeys, processedOutbox);
        }
        return new CleanupResult(expiredKeys, processedOutbox);
    }

    public record CleanupResult(int expiredIdempotencyKeys, int processedOutboxEvents) {
    }
}
