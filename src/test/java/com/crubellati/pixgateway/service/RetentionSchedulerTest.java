package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.repository.IdempotencyRecordRepository;
import com.crubellati.pixgateway.repository.OutboxEventRepository;
import com.crubellati.pixgateway.repository.PspWebhookEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RetentionSchedulerTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    private IdempotencyRecordRepository idempotencyRepository;
    private OutboxEventRepository outboxRepository;
    private PspWebhookEventRepository pspEventRepository;
    private AppProperties properties;
    private RetentionScheduler scheduler;

    @BeforeEach
    void setUp() {
        idempotencyRepository = mock(IdempotencyRecordRepository.class);
        outboxRepository = mock(OutboxEventRepository.class);
        pspEventRepository = mock(PspWebhookEventRepository.class);
        properties = new AppProperties();
        properties.getRetention().setProcessedOutboxRetention(Duration.ofDays(7));
        properties.getRetention().setProcessedPspEventsRetention(Duration.ofDays(3));
        scheduler = new RetentionScheduler(idempotencyRepository, outboxRepository, pspEventRepository,
                properties, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void runCleanupDeletesEachTableUsingItsConfiguredRetentionWindow() {
        Instant outboxCutoff = NOW.minus(Duration.ofDays(7));
        Instant pspEventsCutoff = NOW.minus(Duration.ofDays(3));
        when(idempotencyRepository.deleteExpired(NOW)).thenReturn(2);
        when(outboxRepository.deleteProcessedBefore(outboxCutoff)).thenReturn(5);
        when(pspEventRepository.deleteProcessedBefore(pspEventsCutoff)).thenReturn(3);

        RetentionScheduler.CleanupResult result = scheduler.runCleanup();

        assertThat(result).isEqualTo(new RetentionScheduler.CleanupResult(2, 5, 3));
        verify(idempotencyRepository).deleteExpired(NOW);
        verify(outboxRepository).deleteProcessedBefore(outboxCutoff);
        verify(pspEventRepository).deleteProcessedBefore(pspEventsCutoff);
    }

    @Test
    void runCleanupReturnsZeroesWhenNothingExpired() {
        RetentionScheduler.CleanupResult result = scheduler.runCleanup();

        assertThat(result.expiredIdempotencyKeys()).isZero();
        assertThat(result.processedOutboxEvents()).isZero();
        assertThat(result.processedPspWebhookEvents()).isZero();
    }

    @Test
    void scheduledCleanupDoesNothingWhenRetentionIsDisabled() {
        properties.getRetention().setEnabled(false);

        scheduler.scheduledCleanup();

        verifyNoInteractions(idempotencyRepository, outboxRepository, pspEventRepository);
    }

    @Test
    void scheduledCleanupRunsWhenEnabled() {
        scheduler.scheduledCleanup();

        verify(idempotencyRepository).deleteExpired(NOW);
        verify(outboxRepository).deleteProcessedBefore(any());
        verify(pspEventRepository).deleteProcessedBefore(any());
    }

    @Test
    void scheduledCleanupSwallowsRepositoryFailuresWithoutCrashingTheScheduler() {
        when(idempotencyRepository.deleteExpired(any())).thenThrow(new IllegalStateException("database unavailable"));

        assertThatCode(() -> scheduler.scheduledCleanup()).doesNotThrowAnyException();
        verify(outboxRepository, org.mockito.Mockito.never()).deleteProcessedBefore(any());
    }
}
