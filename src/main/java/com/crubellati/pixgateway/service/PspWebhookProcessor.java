package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.OptimisticRetry;
import com.crubellati.pixgateway.domain.Charge;
import com.crubellati.pixgateway.domain.ChargeStatus;
import com.crubellati.pixgateway.domain.LedgerEntry;
import com.crubellati.pixgateway.domain.LedgerEntryType;
import com.crubellati.pixgateway.domain.PspWebhookEvent;
import com.crubellati.pixgateway.domain.Wallet;
import com.crubellati.pixgateway.repository.ChargeRepository;
import com.crubellati.pixgateway.repository.LedgerEntryRepository;
import com.crubellati.pixgateway.repository.OutboxEventRepository;
import com.crubellati.pixgateway.repository.PspWebhookEventRepository;
import com.crubellati.pixgateway.repository.WalletRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;

/**
 * Consumes PSP confirmation events asynchronously and settles the charge atomically:
 * PSP event row + charge status + wallet credit + ledger entry + outbox event all commit together.
 *
 * Idempotency & concurrency:
 *  - psp_webhook_events PK (eventId) rejects duplicated events
 *  - charge state machine ignores events for charges that are not PENDING
 *  - @Version on Charge/Wallet + OptimisticRetry resolves concurrent distinct events for the same charge
 */
@Service
public class PspWebhookProcessor {

    private static final Logger log = LoggerFactory.getLogger(PspWebhookProcessor.class);
    public static final String EVENT_PAYMENT_CONFIRMED = "pix.payment.confirmed";

    private final ObjectMapper objectMapper;
    private final PspWebhookEventRepository pspEventRepository;
    private final ChargeRepository chargeRepository;
    private final WalletRepository walletRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final OptimisticRetry optimisticRetry;
    private final Clock clock;

    public PspWebhookProcessor(ObjectMapper objectMapper,
                               PspWebhookEventRepository pspEventRepository,
                               ChargeRepository chargeRepository,
                               WalletRepository walletRepository,
                               LedgerEntryRepository ledgerEntryRepository,
                               OutboxEventRepository outboxEventRepository,
                               OptimisticRetry optimisticRetry,
                               Clock clock) {
        this.objectMapper = objectMapper;
        this.pspEventRepository = pspEventRepository;
        this.chargeRepository = chargeRepository;
        this.walletRepository = walletRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.optimisticRetry = optimisticRetry;
        this.clock = clock;
    }

    public void process(String rawJson) {
        PspWebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawJson, PspWebhookPayload.class);
        } catch (Exception e) {
            log.error("Discarding malformed PSP webhook payload: {}", e.getMessage());
            return;
        }
        if (!EVENT_PAYMENT_CONFIRMED.equals(payload.type())) {
            log.info("Ignoring unsupported PSP event type '{}' ({})", payload.type(), payload.eventId());
            return;
        }
        try {
            optimisticRetry.execute(() -> {
                processConfirmed(payload);
                return null;
            });
        } catch (DataIntegrityViolationException duplicate) {
            log.info("Duplicate PSP event {} ignored (unique constraint)", payload.eventId());
        }
    }

    private void processConfirmed(PspWebhookPayload payload) {
        if (pspEventRepository.existsById(payload.eventId())) {
            log.info("Duplicate PSP event {} ignored (already processed)", payload.eventId());
            return;
        }
        Instant now = clock.instant();
        // Inserted in the same transaction as the settlement: duplicates roll back on the primary key.
        pspEventRepository.saveAndFlush(PspWebhookEvent.create(payload.eventId(), payload.type(), payload.txid(), now));

        Charge charge = chargeRepository.findByTxid(payload.txid()).orElse(null);
        if (charge == null) {
            log.warn("PSP event {} references unknown txid {} — event recorded and ignored", payload.eventId(), payload.txid());
            return;
        }
        if (charge.getStatus() != ChargeStatus.PENDING) {
            log.info("Charge {} is already {} — PSP event {} ignored", charge.getTxid(), charge.getStatus(), payload.eventId());
            return;
        }
        if (payload.amountCents() == null || payload.amountCents() != charge.getAmountCents()) {
            log.warn("PSP event {} amount {} does not match charge {} amount {} — payment ignored",
                    payload.eventId(), payload.amountCents(), charge.getTxid(), charge.getAmountCents());
            return;
        }

        Instant paidAt = payload.paidAt() != null ? payload.paidAt() : now;
        charge.markPaid(payload.endToEndId(), paidAt);
        chargeRepository.save(charge);

        Wallet wallet = walletRepository.findByMerchantId(charge.getMerchantId())
                .orElseThrow(() -> new IllegalStateException("Wallet not found for merchant " + charge.getMerchantId()));
        wallet.credit(charge.getAmountCents(), now);
        walletRepository.save(wallet);

        ledgerEntryRepository.save(LedgerEntry.of(wallet, charge.getMerchantId(), charge.getId(),
                LedgerEntryType.CHARGE_CREDIT, charge.getAmountCents(), wallet.getBalanceCents(),
                "Pix payment of charge " + charge.getTxid(), now));

        outboxEventRepository.save(OutboxEvents.chargePaid(charge, payload.eventId(), objectMapper, now));
        log.info("Charge {} PAID via PSP event {}: wallet {} credited with {} cents",
                charge.getTxid(), payload.eventId(), wallet.getId(), charge.getAmountCents());
    }
}
