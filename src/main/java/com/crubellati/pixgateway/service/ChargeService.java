package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.OptimisticRetry;
import com.crubellati.pixgateway.common.PageResponse;
import com.crubellati.pixgateway.domain.Charge;
import com.crubellati.pixgateway.domain.ChargeStatus;
import com.crubellati.pixgateway.domain.LedgerEntry;
import com.crubellati.pixgateway.domain.LedgerEntryType;
import com.crubellati.pixgateway.domain.Merchant;
import com.crubellati.pixgateway.domain.Wallet;
import com.crubellati.pixgateway.repository.ChargeRepository;
import com.crubellati.pixgateway.repository.LedgerEntryRepository;
import com.crubellati.pixgateway.repository.MerchantRepository;
import com.crubellati.pixgateway.repository.OutboxEventRepository;
import com.crubellati.pixgateway.repository.WalletRepository;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.web.dto.ChargeResponse;
import com.crubellati.pixgateway.web.dto.CreateChargeRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class ChargeService {

    private static final Logger log = LoggerFactory.getLogger(ChargeService.class);
    private static final int MAX_PAGE_SIZE = 100;

    private final ChargeRepository chargeRepository;
    private final MerchantRepository merchantRepository;
    private final WalletRepository walletRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final PixPayloadBuilder pixPayloadBuilder;
    private final ObjectMapper objectMapper;
    private final OptimisticRetry optimisticRetry;
    private final Clock clock;

    public ChargeService(ChargeRepository chargeRepository,
                         MerchantRepository merchantRepository,
                         WalletRepository walletRepository,
                         LedgerEntryRepository ledgerEntryRepository,
                         OutboxEventRepository outboxEventRepository,
                         PixPayloadBuilder pixPayloadBuilder,
                         ObjectMapper objectMapper,
                         OptimisticRetry optimisticRetry,
                         Clock clock) {
        this.chargeRepository = chargeRepository;
        this.merchantRepository = merchantRepository;
        this.walletRepository = walletRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.pixPayloadBuilder = pixPayloadBuilder;
        this.objectMapper = objectMapper;
        this.optimisticRetry = optimisticRetry;
        this.clock = clock;
    }

    @Transactional
    public ChargeResponse createCharge(AuthPrincipal principal, CreateChargeRequest request) {
        Merchant merchant = merchantRepository.findById(principal.merchantId())
                .orElseThrow(() -> ApiException.notFound("MERCHANT_NOT_FOUND", "Merchant not found"));
        Instant now = clock.instant();
        int expiresInSeconds = request.expiresInSeconds() == null ? 3600 : request.expiresInSeconds();
        String txid = generateTxid();
        String pixPayload = pixPayloadBuilder.build(
                merchant.getPixKey(), merchant.getName(), "SAO PAULO", txid, request.amountCents());
        String description = request.description() == null || request.description().isBlank()
                ? null : request.description().trim();

        Charge charge = Charge.create(merchant.getId(), txid, request.amountCents(), description,
                pixPayload, now.plusSeconds(expiresInSeconds), now);
        chargeRepository.save(charge);
        log.info("Charge {} created for merchant {} ({} cents, expires at {})",
                txid, merchant.getId(), request.amountCents(), charge.getExpiresAt());
        return ChargeResponse.from(charge);
    }

    @Transactional(readOnly = true)
    public ChargeResponse getCharge(AuthPrincipal principal, String txid) {
        Charge charge = findByTxid(txid);
        assertCanAccess(principal, charge);
        return ChargeResponse.from(charge);
    }

    @Transactional(readOnly = true)
    public PageResponse<ChargeResponse> listCharges(AuthPrincipal principal, ChargeStatus status, int page, int size) {
        if (page < 0) {
            throw ApiException.badRequest("INVALID_PAGE", "page must be >= 0");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("INVALID_PAGE_SIZE", "size must be between 1 and " + MAX_PAGE_SIZE);
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Charge> result;
        if (principal.isAdmin()) {
            result = status == null ? chargeRepository.findAll(pageable) : chargeRepository.findByStatus(status, pageable);
        } else {
            result = status == null
                    ? chargeRepository.findByMerchantId(principal.merchantId(), pageable)
                    : chargeRepository.findByMerchantIdAndStatus(principal.merchantId(), status, pageable);
        }
        return PageResponse.from(result, ChargeResponse::from);
    }

    /**
     * Full or partial refund. When {@code requestedAmountCents} is null the whole remaining amount is refunded.
     * Debits the wallet using optimistic locking (@Version) with automatic retry:
     * concurrent refunds/payouts are serialized by the version column, so the balance can never go negative.
     */
    public ChargeResponse refund(AuthPrincipal principal, String txid, Long requestedAmountCents) {
        return optimisticRetry.execute(() -> {
            Charge charge = findByTxid(txid);
            assertCanAccess(principal, charge);
            if (charge.getStatus() == ChargeStatus.REFUNDED) {
                throw ApiException.conflict("CHARGE_ALREADY_REFUNDED", "Charge was already fully refunded");
            }
            if (charge.getStatus() != ChargeStatus.PAID && charge.getStatus() != ChargeStatus.PARTIALLY_REFUNDED) {
                throw ApiException.conflict("CHARGE_NOT_REFUNDABLE",
                        "Only PAID or PARTIALLY_REFUNDED charges can be refunded (current status: " + charge.getStatus() + ")");
            }
            long remaining = charge.remainingRefundableCents();
            if (requestedAmountCents != null && requestedAmountCents <= 0) {
                throw ApiException.badRequest("INVALID_REFUND_AMOUNT", "Refund amount must be positive");
            }
            long refundAmount = requestedAmountCents == null ? remaining : requestedAmountCents;
            if (refundAmount > remaining) {
                throw ApiException.unprocessable("REFUND_EXCEEDS_REMAINING",
                        "Refund amount exceeds the remaining refundable amount",
                        Map.of("remainingRefundableCents", remaining, "requestedAmountCents", refundAmount));
            }

            Instant now = clock.instant();
            Wallet wallet = walletRepository.findByMerchantId(charge.getMerchantId())
                    .orElseThrow(() -> new IllegalStateException("Wallet not found for merchant " + charge.getMerchantId()));
            wallet.debit(refundAmount, now);
            walletRepository.save(wallet);
            ledgerEntryRepository.save(LedgerEntry.of(wallet, charge.getMerchantId(), charge.getId(),
                    LedgerEntryType.REFUND_DEBIT, refundAmount, wallet.getBalanceCents(),
                    "Refund of charge " + charge.getTxid(), now));
            charge.refund(refundAmount, now);
            chargeRepository.save(charge);
            outboxEventRepository.save(OutboxEvents.chargeRefunded(charge, refundAmount, objectMapper, now));
            log.info("Charge {} refunded {} cents (status {}, total refunded {}/{}) for merchant {}",
                    charge.getTxid(), refundAmount, charge.getStatus(), charge.getRefundedAmountCents(),
                    charge.getAmountCents(), charge.getMerchantId());
            return ChargeResponse.from(charge);
        });
    }

    @Scheduled(fixedDelayString = "${app.charges.expiry-interval-ms:30000}",
            initialDelayString = "${app.charges.expiry-interval-ms:30000}")
    public void expirePendingCharges() {
        List<Charge> expiredCandidates = chargeRepository.findTop100ByStatusAndExpiresAtBeforeOrderByExpiresAtAsc(
                ChargeStatus.PENDING, clock.instant());
        for (Charge candidate : expiredCandidates) {
            try {
                optimisticRetry.execute(() -> {
                    Charge fresh = chargeRepository.findByTxid(candidate.getTxid()).orElse(null);
                    if (fresh != null && fresh.getStatus() == ChargeStatus.PENDING
                            && fresh.getExpiresAt().isBefore(clock.instant())) {
                        Instant now = clock.instant();
                        fresh.markExpired();
                        chargeRepository.save(fresh);
                        outboxEventRepository.save(OutboxEvents.chargeExpired(fresh, objectMapper, now));
                        log.info("Charge {} expired (charge.expired event queued)", fresh.getTxid());
                    }
                    return null;
                });
            } catch (Exception e) {
                log.warn("Failed to expire charge {}: {}", candidate.getTxid(), e.getMessage());
            }
        }
    }

    private Charge findByTxid(String txid) {
        return chargeRepository.findByTxid(txid)
                .orElseThrow(() -> ApiException.notFound("CHARGE_NOT_FOUND", "Charge not found: " + txid));
    }

    private void assertCanAccess(AuthPrincipal principal, Charge charge) {
        if (!principal.isAdmin() && !charge.getMerchantId().equals(principal.merchantId())) {
            // Do not leak existence of another merchant's charge
            throw ApiException.notFound("CHARGE_NOT_FOUND", "Charge not found: " + charge.getTxid());
        }
    }

    private String generateTxid() {
        for (int attempt = 0; attempt < 5; attempt++) {
            String candidate = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT).substring(0, 25);
            if (!chargeRepository.existsByTxid(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Unable to generate a unique txid");
    }
}
