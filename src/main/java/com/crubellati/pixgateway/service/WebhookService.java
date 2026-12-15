package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.common.PageResponse;
import com.crubellati.pixgateway.domain.DeliveryStatus;
import com.crubellati.pixgateway.domain.WebhookDelivery;
import com.crubellati.pixgateway.domain.WebhookSubscription;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.crubellati.pixgateway.repository.WebhookDeliveryRepository;
import com.crubellati.pixgateway.repository.WebhookSubscriptionRepository;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.security.SecretCipher;
import com.crubellati.pixgateway.web.dto.CreateSubscriptionRequest;
import com.crubellati.pixgateway.web.dto.DeliveryResponse;
import com.crubellati.pixgateway.web.dto.SubscriptionResponse;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.time.Clock;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
public class WebhookService {

    private static final Set<String> SUPPORTED_EVENTS = Set.of("charge.paid", "charge.refunded", "charge.expired");
    private static final int SECRET_RANDOM_BYTES = 16;

    private final WebhookSubscriptionRepository subscriptionRepository;
    private final WebhookDeliveryRepository deliveryRepository;
    private final TransactionTemplate transactionTemplate;
    private final MessageBus messageBus;
    private final SecretCipher secretCipher;
    private final Clock clock;

    public WebhookService(WebhookSubscriptionRepository subscriptionRepository,
                          WebhookDeliveryRepository deliveryRepository,
                          TransactionTemplate transactionTemplate,
                          MessageBus messageBus,
                          SecretCipher secretCipher,
                          Clock clock) {
        this.subscriptionRepository = subscriptionRepository;
        this.deliveryRepository = deliveryRepository;
        this.transactionTemplate = transactionTemplate;
        this.messageBus = messageBus;
        this.secretCipher = secretCipher;
        this.clock = clock;
    }

    @Transactional
    public SubscriptionResponse createSubscription(AuthPrincipal principal, CreateSubscriptionRequest request) {
        String normalizedUrl = validateUrl(request.url());
        String events = normalizeEvents(request.events());
        String plaintextSecret = generateSecret();
        WebhookSubscription subscription = WebhookSubscription.create(
                principal.merchantId(), normalizedUrl, secretCipher.encrypt(plaintextSecret), events, clock.instant());
        subscriptionRepository.save(subscription);
        // The plaintext secret is disclosed only in this response; only its AES-GCM ciphertext is persisted.
        return SubscriptionResponse.from(subscription, plaintextSecret);
    }

    @Transactional(readOnly = true)
    public List<SubscriptionResponse> listSubscriptions(AuthPrincipal principal) {
        return subscriptionRepository.findByMerchantIdOrderByCreatedAtDesc(principal.merchantId())
                .stream()
                .map(subscription -> SubscriptionResponse.from(subscription, null))
                .toList();
    }

    @Transactional
    public SubscriptionResponse rotateSecret(AuthPrincipal principal, UUID subscriptionId) {
        WebhookSubscription subscription = subscriptionRepository
                .findByIdAndMerchantId(subscriptionId, principal.merchantId())
                .orElseThrow(() -> ApiException.notFound("WEBHOOK_SUBSCRIPTION_NOT_FOUND", "Subscription not found"));
        if (!subscription.isActive()) {
            throw ApiException.conflict("WEBHOOK_SUBSCRIPTION_INACTIVE", "Cannot rotate the secret of an inactive subscription");
        }
        String plaintextSecret = generateSecret();
        subscription.rotateSecret(secretCipher.encrypt(plaintextSecret));
        subscriptionRepository.save(subscription);
        return SubscriptionResponse.from(subscription, plaintextSecret);
    }

    @Transactional
    public void deleteSubscription(AuthPrincipal principal, UUID subscriptionId) {
        WebhookSubscription subscription = subscriptionRepository
                .findByIdAndMerchantId(subscriptionId, principal.merchantId())
                .orElseThrow(() -> ApiException.notFound("WEBHOOK_SUBSCRIPTION_NOT_FOUND", "Subscription not found"));
        subscription.deactivate();
        subscriptionRepository.save(subscription);
    }

    @Transactional(readOnly = true)
    public PageResponse<DeliveryResponse> listDeliveries(AuthPrincipal principal, DeliveryStatus status, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw ApiException.badRequest("INVALID_PAGINATION", "page must be >= 0 and size between 1 and 100");
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<WebhookDelivery> result;
        if (principal.isAdmin()) {
            result = status == null ? deliveryRepository.findAll(pageable) : deliveryRepository.findByStatus(status, pageable);
        } else {
            result = status == null
                    ? deliveryRepository.findByMerchantId(principal.merchantId(), pageable)
                    : deliveryRepository.findByMerchantIdAndStatus(principal.merchantId(), status, pageable);
        }
        return PageResponse.from(result, DeliveryResponse::from);
    }

    public DeliveryResponse replayDelivery(AuthPrincipal principal, UUID deliveryId) {
        DeliveryResponse response = transactionTemplate.execute(status -> {
            WebhookDelivery delivery = deliveryRepository.findById(deliveryId)
                    .orElseThrow(() -> ApiException.notFound("DELIVERY_NOT_FOUND", "Delivery not found"));
            if (!principal.isAdmin() && !delivery.getMerchantId().equals(principal.merchantId())) {
                throw ApiException.notFound("DELIVERY_NOT_FOUND", "Delivery not found");
            }
            if (delivery.getStatus() == DeliveryStatus.DELIVERED) {
                throw ApiException.conflict("DELIVERY_ALREADY_DELIVERED", "Delivery was already delivered");
            }
            delivery.resetForReplay(clock.instant());
            deliveryRepository.save(delivery);
            return DeliveryResponse.from(delivery);
        });
        if (response != null) {
            messageBus.publish(QueueNames.WEBHOOK_DELIVERIES, deliveryId.toString());
        }
        return response;
    }

    private static String generateSecret() {
        return "whsec_" + HmacUtils.randomHex(SECRET_RANDOM_BYTES);
    }

    private static String validateUrl(String rawUrl) {
        String value = rawUrl.trim();
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) || uri.getHost() == null) {
                throw new IllegalArgumentException("not absolute http(s)");
            }
            return uri.toString();
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_WEBHOOK_URL", "Webhook URL must be an absolute http(s) URL");
        }
    }

    private static String normalizeEvents(List<String> events) {
        if (events == null || events.isEmpty()) {
            return "*";
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String event : events) {
            if (event == null || event.isBlank()) {
                continue;
            }
            String value = event.trim().toLowerCase(Locale.ROOT);
            if (value.equals("*")) {
                return "*";
            }
            if (!SUPPORTED_EVENTS.contains(value)) {
                throw ApiException.badRequest("UNSUPPORTED_EVENT",
                        "Unsupported event '" + event + "'. Supported: " + Arrays.toString(SUPPORTED_EVENTS.toArray()));
            }
            normalized.add(value);
        }
        return normalized.isEmpty() ? "*" : String.join(",", normalized);
    }
}
