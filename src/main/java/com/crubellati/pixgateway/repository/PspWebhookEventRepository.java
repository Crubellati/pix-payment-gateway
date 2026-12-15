package com.crubellati.pixgateway.repository;

import com.crubellati.pixgateway.domain.PspWebhookEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

public interface PspWebhookEventRepository extends JpaRepository<PspWebhookEvent, String> {

    @Modifying
    @Transactional
    @Query("delete from PspWebhookEvent e where e.processedAt < :cutoff")
    int deleteProcessedBefore(@Param("cutoff") Instant cutoff);
}
