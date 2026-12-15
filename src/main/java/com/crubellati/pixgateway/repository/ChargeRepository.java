package com.crubellati.pixgateway.repository;

import com.crubellati.pixgateway.domain.Charge;
import com.crubellati.pixgateway.domain.ChargeStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ChargeRepository extends JpaRepository<Charge, UUID> {

    Optional<Charge> findByTxid(String txid);

    boolean existsByTxid(String txid);

    Page<Charge> findByMerchantId(UUID merchantId, Pageable pageable);

    Page<Charge> findByMerchantIdAndStatus(UUID merchantId, ChargeStatus status, Pageable pageable);

    Page<Charge> findByStatus(ChargeStatus status, Pageable pageable);

    List<Charge> findTop100ByStatusAndExpiresAtBeforeOrderByExpiresAtAsc(ChargeStatus status, Instant expiresAt);
}
