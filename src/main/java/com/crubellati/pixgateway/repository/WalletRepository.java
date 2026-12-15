package com.crubellati.pixgateway.repository;

import com.crubellati.pixgateway.domain.Wallet;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface WalletRepository extends JpaRepository<Wallet, UUID> {

    Optional<Wallet> findByMerchantId(UUID merchantId);
}
