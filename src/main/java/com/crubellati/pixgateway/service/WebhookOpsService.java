package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.domain.DeliveryStatus;
import com.crubellati.pixgateway.domain.WebhookDelivery;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.crubellati.pixgateway.repository.WebhookDeliveryRepository;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.web.dto.WebhookStatsResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Operational endpoints for webhook deliveries: aggregated counters and bulk replay of dead letters.
 */
@Service
public class WebhookOpsService {

    private static final Logger log = LoggerFactory.getLogger(WebhookOpsService.class);

    private final WebhookDeliveryRepository deliveryRepository;
    private final MessageBus messageBus;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public WebhookOpsService(WebhookDeliveryRepository deliveryRepository,
                             MessageBus messageBus,
                             TransactionTemplate transactionTemplate,
                             Clock clock) {
        this.deliveryRepository = deliveryRepository;
        this.messageBus = messageBus;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    public WebhookStatsResponse stats(AuthPrincipal principal) {
        long total;
        long delivered;
        long failed;
        long pending;
        long deadLetter;
        if (principal.isAdmin()) {
            total = deliveryRepository.count();
            delivered = deliveryRepository.countByStatus(DeliveryStatus.DELIVERED);
            failed = deliveryRepository.countByStatus(DeliveryStatus.FAILED);
            pending = deliveryRepository.countByStatus(DeliveryStatus.PENDING);
            deadLetter = deliveryRepository.countByStatus(DeliveryStatus.DEAD_LETTER);
        } else {
            UUID merchantId = principal.merchantId();
            total = deliveryRepository.countByMerchantId(merchantId);
            delivered = deliveryRepository.countByMerchantIdAndStatus(merchantId, DeliveryStatus.DELIVERED);
            failed = deliveryRepository.countByMerchantIdAndStatus(merchantId, DeliveryStatus.FAILED);
            pending = deliveryRepository.countByMerchantIdAndStatus(merchantId, DeliveryStatus.PENDING);
            deadLetter = deliveryRepository.countByMerchantIdAndStatus(merchantId, DeliveryStatus.DEAD_LETTER);
        }
        double successRate = total == 0 ? 0.0 : Math.round(((double) delivered / total) * 10_000d) / 10_000d;
        return new WebhookStatsResponse(total, delivered, failed, pending, deadLetter, successRate);
    }

    /**
     * Resets every DEAD_LETTER delivery (of the merchant, or all when called by an admin) to PENDING with
     * attempts = 0 and republishes them to the delivery queue after the transaction commits.
     */
    public int replayDeadLetters(AuthPrincipal principal) {
        List<UUID> replayedIds = transactionTemplate.execute(status -> {
            List<WebhookDelivery> deadLetters = principal.isAdmin()
                    ? deliveryRepository.findByStatus(DeliveryStatus.DEAD_LETTER)
                    : deliveryRepository.findByMerchantIdAndStatus(principal.merchantId(), DeliveryStatus.DEAD_LETTER);
            Instant now = clock.instant();
            for (WebhookDelivery delivery : deadLetters) {
                delivery.resetForReplay(now);
                deliveryRepository.save(delivery);
            }
            return deadLetters.stream().map(WebhookDelivery::getId).toList();
        });
        if (replayedIds == null || replayedIds.isEmpty()) {
            return 0;
        }
        for (UUID id : replayedIds) {
            messageBus.publish(QueueNames.WEBHOOK_DELIVERIES, id.toString());
        }
        log.info("Bulk replay: {} dead-letter delivery(ies) requeued for {}", replayedIds.size(),
                principal.isAdmin() ? "ALL merchants (admin)" : "merchant " + principal.merchantId());
        return replayedIds.size();
    }
}
