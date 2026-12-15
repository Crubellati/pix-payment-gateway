package com.crubellati.pixgateway.repository;

import com.crubellati.pixgateway.domain.DeliveryStatus;
import com.crubellati.pixgateway.domain.WebhookDelivery;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface WebhookDeliveryRepository extends JpaRepository<WebhookDelivery, UUID> {

    Page<WebhookDelivery> findByMerchantId(UUID merchantId, Pageable pageable);

    Page<WebhookDelivery> findByMerchantIdAndStatus(UUID merchantId, DeliveryStatus status, Pageable pageable);

    Page<WebhookDelivery> findByStatus(DeliveryStatus status, Pageable pageable);

    boolean existsByEventIdAndSubscriptionId(UUID eventId, UUID subscriptionId);

    List<WebhookDelivery> findTop100ByStatusInAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(
            Collection<DeliveryStatus> statuses, Instant nextAttemptAt);

    long countByMerchantId(UUID merchantId);

    long countByMerchantIdAndStatus(UUID merchantId, DeliveryStatus status);

    long countByStatus(DeliveryStatus status);

    List<WebhookDelivery> findByMerchantIdAndStatus(UUID merchantId, DeliveryStatus status);

    List<WebhookDelivery> findByStatus(DeliveryStatus status);
}
