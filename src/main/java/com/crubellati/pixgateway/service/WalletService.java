package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.OptimisticRetry;
import com.crubellati.pixgateway.common.PageResponse;
import com.crubellati.pixgateway.domain.LedgerEntry;
import com.crubellati.pixgateway.domain.LedgerEntryType;
import com.crubellati.pixgateway.domain.Wallet;
import com.crubellati.pixgateway.repository.LedgerEntryRepository;
import com.crubellati.pixgateway.repository.WalletRepository;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.web.dto.LedgerEntryResponse;
import com.crubellati.pixgateway.web.dto.PayoutResponse;
import com.crubellati.pixgateway.web.dto.WalletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

@Service
public class WalletService {

    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    private final WalletRepository walletRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final OptimisticRetry optimisticRetry;
    private final Clock clock;

    public WalletService(WalletRepository walletRepository,
                         LedgerEntryRepository ledgerEntryRepository,
                         OptimisticRetry optimisticRetry,
                         Clock clock) {
        this.walletRepository = walletRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.optimisticRetry = optimisticRetry;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public WalletResponse getWallet(AuthPrincipal principal) {
        Wallet wallet = walletRepository.findByMerchantId(principal.merchantId())
                .orElseThrow(() -> ApiException.notFound("WALLET_NOT_FOUND", "Wallet not found"));
        return WalletResponse.from(wallet);
    }

    @Transactional(readOnly = true)
    public PageResponse<LedgerEntryResponse> listLedger(AuthPrincipal principal, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw ApiException.badRequest("INVALID_PAGINATION", "page must be >= 0 and size between 1 and 100");
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return PageResponse.from(ledgerEntryRepository.findByMerchantId(principal.merchantId(), pageable), LedgerEntryResponse::from);
    }

    /**
     * Simulated Pix payout: debits the wallet. Concurrent payouts are protected by JPA @Version
     * (optimistic lock) + automatic retry, and by CHECK (balance_cents >= 0) in the database.
     */
    public PayoutResponse payout(AuthPrincipal principal, long amountCents) {
        return optimisticRetry.execute(() -> {
            Wallet wallet = walletRepository.findByMerchantId(principal.merchantId())
                    .orElseThrow(() -> ApiException.notFound("WALLET_NOT_FOUND", "Wallet not found"));
            Instant now = clock.instant();
            wallet.debit(amountCents, now);
            walletRepository.save(wallet);
            LedgerEntry entry = ledgerEntryRepository.save(LedgerEntry.of(wallet, principal.merchantId(), null,
                    LedgerEntryType.PAYOUT_DEBIT, amountCents, wallet.getBalanceCents(),
                    "Pix payout requested by merchant", now));
            log.info("Payout {} debited {} cents from merchant {} (balance now {})",
                    entry.getId(), amountCents, principal.merchantId(), wallet.getBalanceCents());
            return new PayoutResponse(entry.getId(), amountCents, wallet.getBalanceCents(), now);
        });
    }
}
