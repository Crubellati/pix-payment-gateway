package com.crubellati.pixgateway.repository;

import com.crubellati.pixgateway.domain.OutboxEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

    List<OutboxEvent> findByProcessedAtIsNullOrderByCreatedAtAsc();
}
