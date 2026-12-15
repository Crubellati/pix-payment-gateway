package com.crubellati.pixgateway.repository;

import com.crubellati.pixgateway.domain.PspWebhookEvent;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PspWebhookEventRepository extends JpaRepository<PspWebhookEvent, String> {
}
