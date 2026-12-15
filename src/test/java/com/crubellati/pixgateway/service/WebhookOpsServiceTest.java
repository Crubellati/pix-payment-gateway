package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.domain.DeliveryStatus;
import com.crubellati.pixgateway.domain.Role;
import com.crubellati.pixgateway.domain.WebhookDelivery;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.crubellati.pixgateway.repository.WebhookDeliveryRepository;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.web.dto.WebhookStatsResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WebhookOpsServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    private WebhookDeliveryRepository deliveryRepository;
    private MessageBus messageBus;
    private TransactionTemplate transactionTemplate;
    private WebhookOpsService service;
    private final AuthPrincipal merchant = new AuthPrincipal(UUID.randomUUID(), "merchant@test.dev", "Merchant", Role.MERCHANT);
    private final AuthPrincipal admin = new AuthPrincipal(UUID.randomUUID(), "admin@test.dev", "Admin", Role.ADMIN);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        deliveryRepository = mock(WebhookDeliveryRepository.class);
        messageBus = mock(MessageBus.class);
        transactionTemplate = mock(TransactionTemplate.class);
        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<Object> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        service = new WebhookOpsService(deliveryRepository, messageBus, transactionTemplate, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private WebhookDelivery deadLetter() {
        WebhookDelivery delivery = WebhookDelivery.create(UUID.randomUUID(), merchant.merchantId(), UUID.randomUUID(),
                "charge.paid", "{\"type\":\"charge.paid\"}", 3, NOW.minusSeconds(60));
        delivery.markDeadLetter(500, "Subscriber returned HTTP 500", NOW.minusSeconds(30));
        return delivery;
    }

    @Test
    void statsForMerchantComputesCountersAndSuccessRate() {
        when(deliveryRepository.countByMerchantId(merchant.merchantId())).thenReturn(10L);
        when(deliveryRepository.countByMerchantIdAndStatus(merchant.merchantId(), DeliveryStatus.DELIVERED)).thenReturn(7L);
        when(deliveryRepository.countByMerchantIdAndStatus(merchant.merchantId(), DeliveryStatus.FAILED)).thenReturn(1L);
        when(deliveryRepository.countByMerchantIdAndStatus(merchant.merchantId(), DeliveryStatus.PENDING)).thenReturn(1L);
        when(deliveryRepository.countByMerchantIdAndStatus(merchant.merchantId(), DeliveryStatus.DEAD_LETTER)).thenReturn(1L);

        WebhookStatsResponse stats = service.stats(merchant);

        assertThat(stats.total()).isEqualTo(10L);
        assertThat(stats.delivered()).isEqualTo(7L);
        assertThat(stats.failed()).isEqualTo(1L);
        assertThat(stats.pending()).isEqualTo(1L);
        assertThat(stats.deadLetter()).isEqualTo(1L);
        assertThat(stats.successRate()).isEqualTo(0.7);
        verify(deliveryRepository, never()).count();
        verify(deliveryRepository, never()).countByStatus(any());
    }

    @Test
    void statsHandlesMerchantWithNoDeliveries() {
        WebhookStatsResponse stats = service.stats(merchant);

        assertThat(stats.total()).isZero();
        assertThat(stats.successRate()).isEqualTo(0.0);
        assertThat(stats.deadLetter()).isZero();
    }

    @Test
    void statsForAdminUsesGlobalCounters() {
        when(deliveryRepository.count()).thenReturn(5L);
        when(deliveryRepository.countByStatus(DeliveryStatus.DELIVERED)).thenReturn(4L);
        when(deliveryRepository.countByStatus(DeliveryStatus.FAILED)).thenReturn(0L);
        when(deliveryRepository.countByStatus(DeliveryStatus.PENDING)).thenReturn(0L);
        when(deliveryRepository.countByStatus(DeliveryStatus.DEAD_LETTER)).thenReturn(1L);

        WebhookStatsResponse stats = service.stats(admin);

        assertThat(stats.total()).isEqualTo(5L);
        assertThat(stats.delivered()).isEqualTo(4L);
        assertThat(stats.deadLetter()).isEqualTo(1L);
        assertThat(stats.successRate()).isEqualTo(0.8);
        verify(deliveryRepository, never()).countByMerchantId(any());
    }

    @Test
    void replayDeadLettersResetsDeliveriesAndPublishesEachAfterCommit() {
        WebhookDelivery first = deadLetter();
        WebhookDelivery second = deadLetter();
        when(deliveryRepository.findByMerchantIdAndStatus(merchant.merchantId(), DeliveryStatus.DEAD_LETTER))
                .thenReturn(List.of(first, second));

        int replayed = service.replayDeadLetters(merchant);

        assertThat(replayed).isEqualTo(2);
        for (WebhookDelivery delivery : List.of(first, second)) {
            assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.PENDING);
            assertThat(delivery.getAttempts()).isZero();
            assertThat(delivery.getNextAttemptAt()).isEqualTo(NOW);
            verify(deliveryRepository).save(delivery);
            verify(messageBus).publish(QueueNames.WEBHOOK_DELIVERIES, delivery.getId().toString());
        }
        verify(deliveryRepository, never()).findByStatus(any());
    }

    @Test
    void replayDeadLettersReturnsZeroWhenNothingIsDeadLettered() {
        when(deliveryRepository.findByMerchantIdAndStatus(merchant.merchantId(), DeliveryStatus.DEAD_LETTER))
                .thenReturn(List.of());

        int replayed = service.replayDeadLetters(merchant);

        assertThat(replayed).isZero();
        verify(deliveryRepository, never()).save(any());
        verifyNoInteractions(messageBus);
    }

    @Test
    void adminReplayDeadLettersUsesGlobalQuery() {
        WebhookDelivery dead = deadLetter();
        when(deliveryRepository.findByStatus(DeliveryStatus.DEAD_LETTER)).thenReturn(List.of(dead));

        int replayed = service.replayDeadLetters(admin);

        assertThat(replayed).isEqualTo(1);
        assertThat(dead.getStatus()).isEqualTo(DeliveryStatus.PENDING);
        verify(deliveryRepository, never()).findByMerchantIdAndStatus(any(), any());
        verify(deliveryRepository, times(1)).save(dead);
        verify(messageBus, times(1)).publish(QueueNames.WEBHOOK_DELIVERIES, dead.getId().toString());
        verify(messageBus, times(1)).publish(anyString(), anyString());
    }
}
