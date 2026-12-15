package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.domain.DeliveryStatus;
import com.crubellati.pixgateway.domain.WebhookDelivery;
import com.crubellati.pixgateway.domain.WebhookSubscription;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.crubellati.pixgateway.repository.WebhookDeliveryRepository;
import com.crubellati.pixgateway.repository.WebhookSubscriptionRepository;
import com.crubellati.pixgateway.security.SecretCipher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebhookDeliveryServiceTest {

    static class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    private WebhookDeliveryRepository deliveryRepository;
    private WebhookSubscriptionRepository subscriptionRepository;
    private WebhookHttpClient httpClient;
    private MessageBus messageBus;
    private TransactionTemplate transactionTemplate;
    private AppProperties properties;
    private MutableClock clock;
    private WebhookDeliveryService service;
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final Map<UUID, WebhookDelivery> deliveries = new HashMap<>();
    private final Map<UUID, WebhookSubscription> subscriptions = new HashMap<>();
    private final UUID merchantId = UUID.randomUUID();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        deliveries.clear();
        subscriptions.clear();
        deliveryRepository = mock(WebhookDeliveryRepository.class);
        subscriptionRepository = mock(WebhookSubscriptionRepository.class);
        httpClient = mock(WebhookHttpClient.class);
        messageBus = mock(MessageBus.class);
        transactionTemplate = mock(TransactionTemplate.class);
        properties = new AppProperties();
        properties.getWebhooks().setMaxAttempts(3);
        properties.getWebhooks().setRetryBaseDelay(Duration.ofSeconds(5));
        properties.getWebhooks().setRetryMaxDelay(Duration.ofMinutes(10));
        properties.getWebhooks().setVisibilityTimeout(Duration.ofSeconds(30));
        // Generous circuit breaker defaults; the breaker test overrides and rebuilds the service
        properties.getWebhooks().getCircuitBreaker().setSlidingWindowSize(20);
        properties.getWebhooks().getCircuitBreaker().setMinimumNumberOfCalls(10);
        properties.getWebhooks().getCircuitBreaker().setFailureRateThreshold(50f);
        properties.getWebhooks().getCircuitBreaker().setWaitDurationInOpenState(Duration.ofHours(1));
        clock = new MutableClock(Instant.parse("2026-01-01T12:00:00Z"));

        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<Object> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        when(deliveryRepository.findById(any())).thenAnswer(inv -> Optional.ofNullable(deliveries.get(inv.getArgument(0))));
        when(deliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> {
            WebhookDelivery delivery = inv.getArgument(0);
            deliveries.put(delivery.getId(), delivery);
            return delivery;
        });
        when(deliveryRepository.saveAndFlush(any(WebhookDelivery.class))).thenAnswer(inv -> {
            WebhookDelivery delivery = inv.getArgument(0);
            deliveries.put(delivery.getId(), delivery);
            return delivery;
        });
        when(subscriptionRepository.findById(any())).thenAnswer(inv -> Optional.ofNullable(subscriptions.get(inv.getArgument(0))));

        rebuildService();
    }

    private void rebuildService() {
        service = new WebhookDeliveryService(deliveryRepository, subscriptionRepository, httpClient,
                new WebhookCircuitBreakers(properties), messageBus, objectMapper, transactionTemplate,
                properties, new SecretCipher(properties), clock, new SimpleMeterRegistry());
    }

    private WebhookDelivery newDelivery(String url, int maxAttempts) {
        WebhookSubscription subscription = WebhookSubscription.create(merchantId, url, "unit-test-webhook-secret", "*", clock.instant());
        subscriptions.put(subscription.getId(), subscription);
        WebhookDelivery delivery = WebhookDelivery.create(subscription.getId(), merchantId, UUID.randomUUID(),
                "charge.paid", "{\"id\":\"evt_1\",\"type\":\"charge.paid\"}", maxAttempts, clock.instant());
        deliveries.put(delivery.getId(), delivery);
        return delivery;
    }

    @Test
    void deliversSignedWebhookOnSuccess() {
        WebhookDelivery delivery = newDelivery("https://merchant.test/ok", 3);
        when(httpClient.post(anyString(), anyMap(), anyString())).thenReturn(new WebhookHttpResult(200, null));

        service.attemptDelivery(delivery.getId());

        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.DELIVERED);
        assertThat(delivery.getAttempts()).isEqualTo(1);
        assertThat(delivery.getDeliveredAt()).isEqualTo(clock.instant());
        assertThat(delivery.getLastStatusCode()).isEqualTo(200);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> headersCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<String> bodyCaptor = ArgumentCaptor.forClass(String.class);
        verify(httpClient).post(eq("https://merchant.test/ok"), headersCaptor.capture(), bodyCaptor.capture());
        Map<String, String> headers = headersCaptor.getValue();
        String timestamp = headers.get("X-Pix-Timestamp");
        assertThat(headers.get("X-Pix-Event")).isEqualTo("charge.paid");
        assertThat(headers.get("X-Pix-Signature"))
                .isEqualTo("sha256=" + HmacUtils.hmacSha256Hex("unit-test-webhook-secret", timestamp + "." + bodyCaptor.getValue()));
        verify(messageBus, never()).publish(eq(QueueNames.WEBHOOK_DLQ), anyString());
    }

    @Test
    void retriesWithExponentialBackoffThenMovesToDeadLetter() throws Exception {
        WebhookDelivery delivery = newDelivery("https://merchant.test/fail", 3);
        when(httpClient.post(anyString(), anyMap(), anyString())).thenReturn(new WebhookHttpResult(500, null));

        service.attemptDelivery(delivery.getId());
        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.FAILED);
        assertThat(delivery.getAttempts()).isEqualTo(1);
        assertThat(delivery.getLastStatusCode()).isEqualTo(500);
        assertThat(delivery.getNextAttemptAt()).isEqualTo(clock.instant().plusSeconds(5));

        // Not due yet: ignored
        service.attemptDelivery(delivery.getId());
        assertThat(delivery.getAttempts()).isEqualTo(1);
        verify(httpClient, times(1)).post(anyString(), anyMap(), anyString());

        clock.advance(Duration.ofSeconds(5));
        service.attemptDelivery(delivery.getId());
        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.FAILED);
        assertThat(delivery.getAttempts()).isEqualTo(2);
        assertThat(delivery.getNextAttemptAt()).isEqualTo(clock.instant().plusSeconds(10));

        clock.advance(Duration.ofSeconds(10));
        service.attemptDelivery(delivery.getId());
        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.DEAD_LETTER);
        assertThat(delivery.getAttempts()).isEqualTo(3);
        assertThat(delivery.getLastError()).contains("HTTP 500");
        verify(httpClient, times(3)).post(anyString(), anyMap(), anyString());

        ArgumentCaptor<String> dlqCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageBus).publish(eq(QueueNames.WEBHOOK_DLQ), dlqCaptor.capture());
        JsonNode dlq = objectMapper.readTree(dlqCaptor.getValue());
        assertThat(dlq.get("deliveryId").asText()).isEqualTo(delivery.getId().toString());
        assertThat(dlq.get("attempts").asInt()).isEqualTo(3);
        assertThat(dlq.get("lastStatusCode").asInt()).isEqualTo(500);
        assertThat(dlq.get("eventType").asText()).isEqualTo("charge.paid");
    }

    @Test
    void opensCircuitBreakerAfterRepeatedFailuresAndFailsFast() {
        properties.getWebhooks().setMaxAttempts(5);
        properties.getWebhooks().getCircuitBreaker().setSlidingWindowSize(2);
        properties.getWebhooks().getCircuitBreaker().setMinimumNumberOfCalls(2);
        properties.getWebhooks().getCircuitBreaker().setFailureRateThreshold(50f);
        properties.getWebhooks().getCircuitBreaker().setWaitDurationInOpenState(Duration.ofHours(1));
        rebuildService();
        WebhookDelivery delivery = newDelivery("https://merchant.test/broken", 5);
        when(httpClient.post(anyString(), anyMap(), anyString())).thenReturn(new WebhookHttpResult(503, null));

        service.attemptDelivery(delivery.getId()); // failure 1 -> circuit still closed
        clock.advance(Duration.ofSeconds(5));
        service.attemptDelivery(delivery.getId()); // failure 2 -> circuit OPENS (100% failure rate)
        clock.advance(Duration.ofSeconds(10));
        service.attemptDelivery(delivery.getId()); // OPEN -> fails fast, HTTP not called
        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.FAILED);
        assertThat(delivery.getAttempts()).isEqualTo(3);
        assertThat(delivery.getLastError()).contains("Circuit breaker OPEN");

        clock.advance(Duration.ofSeconds(20));
        service.attemptDelivery(delivery.getId()); // attempt 4 -> still OPEN
        clock.advance(Duration.ofSeconds(40));
        service.attemptDelivery(delivery.getId()); // attempt 5 -> DEAD_LETTER

        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.DEAD_LETTER);
        assertThat(delivery.getAttempts()).isEqualTo(5);
        assertThat(delivery.getLastError()).contains("Circuit breaker OPEN");
        verify(httpClient, times(2)).post(anyString(), anyMap(), anyString());
        verify(messageBus).publish(eq(QueueNames.WEBHOOK_DLQ), anyString());
    }

    @Test
    void corruptSecretIsTreatedAsDeliveryFailureWithBackoffInsteadOfLoopingForever() {
        WebhookSubscription subscription = WebhookSubscription.create(merchantId, "https://merchant.test/bad-secret",
                "enc:v1:not-valid-base64!!!", "*", clock.instant());
        subscriptions.put(subscription.getId(), subscription);
        WebhookDelivery delivery = WebhookDelivery.create(subscription.getId(), merchantId, UUID.randomUUID(),
                "charge.paid", "{\"id\":\"evt_bad\",\"type\":\"charge.paid\"}", 3, clock.instant());
        deliveries.put(delivery.getId(), delivery);

        service.attemptDelivery(delivery.getId());
        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.FAILED);
        assertThat(delivery.getAttempts()).isEqualTo(1);
        assertThat(delivery.getLastError()).contains("Unable to decrypt subscription secret");
        assertThat(delivery.getNextAttemptAt()).isEqualTo(clock.instant().plusSeconds(5));
        verify(httpClient, never()).post(anyString(), anyMap(), anyString());

        clock.advance(Duration.ofSeconds(5));
        service.attemptDelivery(delivery.getId());
        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.FAILED);
        assertThat(delivery.getAttempts()).isEqualTo(2);

        clock.advance(Duration.ofSeconds(10));
        service.attemptDelivery(delivery.getId());
        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.DEAD_LETTER);
        assertThat(delivery.getAttempts()).isEqualTo(3);
        verify(httpClient, never()).post(anyString(), anyMap(), anyString());
        verify(messageBus).publish(eq(QueueNames.WEBHOOK_DLQ), anyString());
    }

    @Test
    void inactiveSubscriptionMovesDeliveryToDeadLetterAndPublishesDlqNotice() throws Exception {
        WebhookDelivery delivery = newDelivery("https://merchant.test/inactive", 3);
        subscriptions.get(delivery.getSubscriptionId()).deactivate();

        service.attemptDelivery(delivery.getId());

        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.DEAD_LETTER);
        assertThat(delivery.getAttempts()).isZero();
        assertThat(delivery.getLastError()).contains("Subscription missing or inactive");
        verify(httpClient, never()).post(anyString(), anyMap(), anyString());

        ArgumentCaptor<String> dlqCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageBus).publish(eq(QueueNames.WEBHOOK_DLQ), dlqCaptor.capture());
        JsonNode notice = objectMapper.readTree(dlqCaptor.getValue());
        assertThat(notice.get("deliveryId").asText()).isEqualTo(delivery.getId().toString());
        assertThat(notice.get("eventType").asText()).isEqualTo("charge.paid");
        assertThat(notice.get("lastError").asText()).contains("Subscription missing or inactive");
        verify(messageBus, never()).publish(eq(QueueNames.WEBHOOK_DELIVERIES), anyString());
    }
}
