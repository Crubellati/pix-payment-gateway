package com.crubellati.pixgateway.repository;

import com.crubellati.pixgateway.domain.LedgerEntry;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, UUID> {

    Page<LedgerEntry> findByMerchantId(UUID merchantId, Pageable pageable);

    List<LedgerEntry> findByMerchantIdOrderByCreatedAtAscIdAsc(UUID merchantId);
}
