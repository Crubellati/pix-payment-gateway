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
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebhookFanoutServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z").plusSeconds(3600);

    private OutboxEventRepository outboxRepository;
    private WebhookSubscriptionRepository subscriptionRepository;
    private WebhookDeliveryRepository deliveryRepository;
    private MessageBus messageBus;
    private ChargeEventBroadcaster broadcaster;
    private TransactionTemplate transactionTemplate;
    private WebhookFanoutService service;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final UUID merchantId = UUID.randomUUID();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        outboxRepository = mock(OutboxEventRepository.class);
        subscriptionRepository = mock(WebhookSubscriptionRepository.class);
        deliveryRepository = mock(WebhookDeliveryRepository.class);
        messageBus = mock(MessageBus.class);
        broadcaster = mock(ChargeEventBroadcaster.class);
        transactionTemplate = mock(TransactionTemplate.class);
        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<Object> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        when(deliveryRepository.saveAndFlush(any(WebhookDelivery.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        service = new WebhookFanoutService(outboxRepository, subscriptionRepository, deliveryRepository,
                messageBus, broadcaster, objectMapper, transactionTemplate, new AppProperties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private OutboxEvent outboxEvent(String eventType) {
        String payload = "{\"id\":\"%s\",\"type\":\"%s\",\"createdAt\":\"%s\",\"data\":{\"txid\":\"ABC\"}}"
                .formatted(UUID.randomUUID(), eventType, NOW);
        return OutboxEvent.create(merchantId, "ABC", eventType, payload, NOW);
    }

    @Test
    void createsDeliveryAndPublishesItForMatchingSubscription() throws Exception {
        OutboxEvent event = outboxEvent("charge.paid");
        UUID eventId = UUID.fromString(objectMapper.readTree(event.getPayload()).get("id").asText());
        WebhookSubscription subscription = WebhookSubscription.create(
                merchantId, "https://merchant.test/hook", "unit-test-secret", "charge.paid,charge.refunded", NOW);
        when(outboxRepository.findById(event.getId())).thenReturn(Optional.of(event));
        when(subscriptionRepository.findByMerchantIdAndActiveTrue(merchantId)).thenReturn(List.of(subscription));
        when(deliveryRepository.existsByEventIdAndSubscriptionId(eventId, subscription.getId())).thenReturn(false);

        service.fanout(event.getId());

        ArgumentCaptor<WebhookDelivery> captor = ArgumentCaptor.forClass(WebhookDelivery.class);
        verify(deliveryRepository).saveAndFlush(captor.capture());
        WebhookDelivery delivery = captor.getValue();
        assertThat(delivery.getEventType()).isEqualTo("charge.paid");
        assertThat(delivery.getPayload()).isEqualTo(event.getPayload());
        assertThat(delivery.getSubscriptionId()).isEqualTo(subscription.getId());
        assertThat(delivery.getMaxAttempts()).isEqualTo(5);
        verify(messageBus).publish(QueueNames.WEBHOOK_DELIVERIES, delivery.getId().toString());
        verify(broadcaster).broadcast(merchantId, "charge.paid", event.getPayload());
    }

    @Test
    void skipsSubscriptionThatDoesNotSubscribeToEventType() {
        OutboxEvent event = outboxEvent("charge.refunded");
        WebhookSubscription subscription = WebhookSubscription.create(
                merchantId, "https://merchant.test/hook", "unit-test-secret", "charge.paid", NOW);
        when(outboxRepository.findById(event.getId())).thenReturn(Optional.of(event));
        when(subscriptionRepository.findByMerchantIdAndActiveTrue(merchantId)).thenReturn(List.of(subscription));

        service.fanout(event.getId());

        verify(deliveryRepository, never()).saveAndFlush(any());
        verify(messageBus, never()).publish(anyString(), anyString());
    }

    @Test
    void doesNotCreateDuplicatedDeliveryForSameEventAndSubscription() throws Exception {
        OutboxEvent event = outboxEvent("charge.paid");
        UUID eventId = UUID.fromString(objectMapper.readTree(event.getPayload()).get("id").asText());
        WebhookSubscription subscription = WebhookSubscription.create(
                merchantId, "https://merchant.test/hook", "unit-test-secret", "*", NOW);
        when(outboxRepository.findById(event.getId())).thenReturn(Optional.of(event));
        when(subscriptionRepository.findByMerchantIdAndActiveTrue(merchantId)).thenReturn(List.of(subscription));
        when(deliveryRepository.existsByEventIdAndSubscriptionId(eventId, subscription.getId())).thenReturn(true);

        service.fanout(event.getId());

        verify(deliveryRepository, never()).saveAndFlush(any());
        verify(messageBus, never()).publish(eq(QueueNames.WEBHOOK_DELIVERIES), anyString());
        verify(broadcaster).broadcast(merchantId, "charge.paid", event.getPayload());
    }
}
