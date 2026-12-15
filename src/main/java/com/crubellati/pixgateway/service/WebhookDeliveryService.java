package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.common.OptimisticRetry;
import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.domain.DeliveryStatus;
import com.crubellati.pixgateway.domain.WebhookDelivery;
import com.crubellati.pixgateway.domain.WebhookSubscription;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.crubellati.pixgateway.repository.WebhookDeliveryRepository;
import com.crubellati.pixgateway.repository.WebhookSubscriptionRepository;
import com.crubellati.pixgateway.security.SecretCipher;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Delivers signed webhooks to merchant endpoints:
 *  - claim step is transactional and protected by @Version (a delivery is processed once per attempt)
 *  - the subscription secret is decrypted after the claim; decryption problems are handled as delivery
 *    failures (backoff -> DLQ) instead of aborting the transaction and looping forever
 *  - HTTP call is wrapped by a per-URL Resilience4j CircuitBreaker
 *  - failures are rescheduled with exponential backoff by WebhookRetryScheduler
 *  - after maxAttempts the delivery becomes DEAD_LETTER and a copy is published to the DLQ queue
 */
@Service
public class WebhookDeliveryService {

    private static final Logger log = LoggerFactory.getLogger(WebhookDeliveryService.class);

    private final WebhookDeliveryRepository deliveryRepository;
    private final WebhookSubscriptionRepository subscriptionRepository;
    private final WebhookHttpClient httpClient;
    private final WebhookCircuitBreakers circuitBreakers;
    private final MessageBus messageBus;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final AppProperties properties;
    private final SecretCipher secretCipher;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public WebhookDeliveryService(WebhookDeliveryRepository deliveryRepository,
                                  WebhookSubscriptionRepository subscriptionRepository,
                                  WebhookHttpClient httpClient,
                                  WebhookCircuitBreakers circuitBreakers,
                                  MessageBus messageBus,
                                  ObjectMapper objectMapper,
                                  TransactionTemplate transactionTemplate,
                                  AppProperties properties,
                                  SecretCipher secretCipher,
                                  Clock clock,
                                  MeterRegistry meterRegistry) {
        this.deliveryRepository = deliveryRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.httpClient = httpClient;
        this.circuitBreakers = circuitBreakers;
        this.messageBus = messageBus;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.secretCipher = secretCipher;
        this.clock = clock;
        this.meterRegistry = meterRegistry;
    }

    public void attemptDelivery(UUID deliveryId) {
        Instant now = clock.instant();
        log.debug("Attempting webhook delivery {}", deliveryId);
        ClaimOutcome outcome;
        try {
            outcome = transactionTemplate.execute(status -> claim(deliveryId, now));
        } catch (RuntimeException ex) {
            if (OptimisticRetry.isOptimisticFailure(ex)) {
                log.debug("Delivery {} was claimed concurrently by another worker", deliveryId);
                return;
            }
            throw ex;
        }
        if (outcome == null) {
            return;
        }
        if (outcome.claim() == null) {
            if (outcome.deadLetterNotice() != null) {
                publishDeadLetter(outcome.deadLetterNotice());
            } else {
                log.debug("Delivery {} not claimed (not found, not due or already finished)", deliveryId);
            }
            return;
        }

        DeliveryClaim claim = outcome.claim();
        WebhookHttpResult result;
        String secret = null;
        try {
            secret = secretCipher.decrypt(claim.encryptedSecret());
        } catch (RuntimeException ex) {
            log.error("Unable to decrypt secret for subscription {} (delivery {}): {}",
                    claim.subscriptionId(), claim.deliveryId(), ex.getMessage());
        }

        if (secret == null) {
            result = new WebhookHttpResult(0, "Unable to decrypt subscription secret");
        } else {
            String timestamp = String.valueOf(clock.instant().getEpochSecond());
            String signature = HmacUtils.hmacSha256Hex(secret, timestamp + "." + claim.payload());
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "application/json");
            headers.put("User-Agent", "PixGateway-Webhooks/1.0");
            headers.put("X-Pix-Event", claim.eventType());
            headers.put("X-Pix-Event-Id", claim.eventId().toString());
            headers.put("X-Pix-Delivery", claim.deliveryId().toString());
            headers.put("X-Pix-Timestamp", timestamp);
            headers.put("X-Pix-Signature", "sha256=" + signature);
            result = callWithCircuitBreaker(claim, headers);
        }

        WebhookHttpResult finalResult = result;
        DeadLetterNotice deadLetter = transactionTemplate.execute(status -> recordResult(claim, finalResult));
        if (deadLetter != null) {
            publishDeadLetter(deadLetter);
        }
    }

    private ClaimOutcome claim(UUID deliveryId, Instant now) {
        WebhookDelivery delivery = deliveryRepository.findById(deliveryId).orElse(null);
        if (delivery == null) {
            return ClaimOutcome.skipped();
        }
        if (delivery.getStatus() == DeliveryStatus.DELIVERED || delivery.getStatus() == DeliveryStatus.DEAD_LETTER) {
            return ClaimOutcome.skipped();
        }
        // nextAttemptAt in the future means: scheduled retry not due yet, or claimed by another worker (visibility timeout)
        if (delivery.getNextAttemptAt().isAfter(now)) {
            log.debug("Delivery {} skipped: nextAttemptAt {} is after now {}", deliveryId, delivery.getNextAttemptAt(), now);
            return ClaimOutcome.skipped();
        }
        WebhookSubscription subscription = subscriptionRepository.findById(delivery.getSubscriptionId()).orElse(null);
        if (subscription == null || !subscription.isActive()) {
            delivery.markDeadLetter(0, "Subscription missing or inactive", now);
            deliveryRepository.save(delivery);
            log.warn("Delivery {} dead-lettered: subscription missing or inactive", delivery.getId());
            DeadLetterNotice notice = new DeadLetterNotice(delivery.getId(), delivery.getMerchantId(),
                    delivery.getSubscriptionId(), delivery.getEventId(), delivery.getEventType(),
                    delivery.getAttempts(), delivery.getLastStatusCode(), delivery.getLastError(), now);
            return ClaimOutcome.deadLettered(notice);
        }
        delivery.claim(now, now.plus(properties.getWebhooks().getVisibilityTimeout()));
        deliveryRepository.saveAndFlush(delivery);
        DeliveryClaim claim = new DeliveryClaim(delivery.getId(), subscription.getId(), subscription.getUrl(),
                subscription.getSecret(), delivery.getEventType(), delivery.getEventId(), delivery.getPayload(),
                delivery.getAttempts(), delivery.getMaxAttempts());
        return ClaimOutcome.claimed(claim);
    }

    private WebhookHttpResult callWithCircuitBreaker(DeliveryClaim claim, Map<String, String> headers) {
        CircuitBreaker circuitBreaker = circuitBreakers.forUrl(claim.url());
        if (!circuitBreaker.tryAcquirePermission()) {
            meterRegistry.counter("pix.webhook.deliveries", "outcome", "circuit_open").increment();
            return new WebhookHttpResult(0, "Circuit breaker OPEN for " + claim.url());
        }
        long startNanos = System.nanoTime();
        try {
            WebhookHttpResult result = httpClient.post(claim.url(), headers, claim.payload());
            long durationNanos = System.nanoTime() - startNanos;
            if (result.success()) {
                circuitBreaker.onSuccess(durationNanos, TimeUnit.NANOSECONDS);
            } else {
                circuitBreaker.onError(durationNanos, TimeUnit.NANOSECONDS, new WebhookDeliveryException(describe(result)));
            }
            return result;
        } catch (RuntimeException ex) {
            circuitBreaker.onError(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS, ex);
            return new WebhookHttpResult(0, ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
    }

    private DeadLetterNotice recordResult(DeliveryClaim claim, WebhookHttpResult result) {
        WebhookDelivery delivery = deliveryRepository.findById(claim.deliveryId()).orElse(null);
        if (delivery == null) {
            return null;
        }
        Instant now = clock.instant();
        if (result.success()) {
            delivery.markDelivered(result.statusCode(), now);
            deliveryRepository.save(delivery);
            meterRegistry.counter("pix.webhook.deliveries", "outcome", "delivered").increment();
            log.info("Webhook delivery {} DELIVERED to {} (event {}, attempt {}/{})",
                    delivery.getId(), claim.url(), claim.eventType(), claim.attempt(), claim.maxAttempts());
            return null;
        }

        String error = describe(result);
        if (delivery.getAttempts() >= claim.maxAttempts()) {
            delivery.markDeadLetter(result.statusCode(), error, now);
            deliveryRepository.save(delivery);
            meterRegistry.counter("pix.webhook.deliveries", "outcome", "dead_letter").increment();
            log.warn("Webhook delivery {} moved to DEAD LETTER after {} attempt(s): {}",
                    delivery.getId(), delivery.getAttempts(), error);
            return new DeadLetterNotice(delivery.getId(), delivery.getMerchantId(), delivery.getSubscriptionId(),
                    delivery.getEventId(), delivery.getEventType(), delivery.getAttempts(),
                    delivery.getLastStatusCode(), delivery.getLastError(), now);
        }

        Duration delay = backoffDelay(delivery.getAttempts());
        Instant nextAttemptAt = now.plus(delay);
        delivery.markFailed(result.statusCode(), error, nextAttemptAt, now);
        deliveryRepository.save(delivery);
        meterRegistry.counter("pix.webhook.deliveries", "outcome", "retry").increment();
        log.warn("Webhook delivery {} attempt {}/{} failed ({}). Next attempt at {}",
                delivery.getId(), delivery.getAttempts(), claim.maxAttempts(), error, nextAttemptAt);
        return null;
    }

    Duration backoffDelay(int attemptsUsed) {
        long base = properties.getWebhooks().getRetryBaseDelay().toMillis();
        long max = properties.getWebhooks().getRetryMaxDelay().toMillis();
        long delay = base;
        for (int i = 1; i < attemptsUsed && delay < max; i++) {
            delay = delay > Long.MAX_VALUE / 2 ? max : delay * 2;
        }
        return Duration.ofMillis(Math.min(delay, max));
    }

    private void publishDeadLetter(DeadLetterNotice notice) {
        try {
            messageBus.publish(QueueNames.WEBHOOK_DLQ, objectMapper.writeValueAsString(notice));
        } catch (Exception e) {
            log.error("Unable to publish dead letter notice for delivery {}: {}", notice.deliveryId(), e.getMessage());
        }
    }

    private static String describe(WebhookHttpResult result) {
        if (result.errorMessage() != null && !result.errorMessage().isBlank()) {
            return result.errorMessage();
        }
        return "Subscriber returned HTTP " + result.statusCode();
    }

    private record DeliveryClaim(UUID deliveryId, UUID subscriptionId, String url, String encryptedSecret,
                                 String eventType, UUID eventId, String payload, int attempt, int maxAttempts) {
    }

    private record ClaimOutcome(DeliveryClaim claim, DeadLetterNotice deadLetterNotice) {
        static ClaimOutcome claimed(DeliveryClaim claim) {
            return new ClaimOutcome(claim, null);
        }

        static ClaimOutcome deadLettered(DeadLetterNotice notice) {
            return new ClaimOutcome(null, notice);
        }

        static ClaimOutcome skipped() {
            return new ClaimOutcome(null, null);
        }
    }

    private record DeadLetterNotice(UUID deliveryId, UUID merchantId, UUID subscriptionId, UUID eventId,
                                    String eventType, int attempts, Integer lastStatusCode,
                                    String lastError, Instant deadAt) {
    }

    private static class WebhookDeliveryException extends RuntimeException {
        WebhookDeliveryException(String message) {
            super(message);
        }
    }
}
