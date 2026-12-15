package com.crubellati.pixgateway.repository;

import com.crubellati.pixgateway.domain.Merchant;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface MerchantRepository extends JpaRepository<Merchant, UUID> {

    Optional<Merchant> findByEmailIgnoreCase(String email);

    boolean existsByEmailIgnoreCase(String email);
}
