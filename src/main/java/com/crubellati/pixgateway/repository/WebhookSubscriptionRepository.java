package com.crubellati.pixgateway.repository;

import com.crubellati.pixgateway.domain.WebhookSubscription;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface WebhookSubscriptionRepository extends JpaRepository<WebhookSubscription, UUID> {

    List<WebhookSubscription> findByMerchantIdOrderByCreatedAtDesc(UUID merchantId);

    List<WebhookSubscription> findByMerchantIdAndActiveTrue(UUID merchantId);

    Optional<WebhookSubscription> findByIdAndMerchantId(UUID id, UUID merchantId);
}
