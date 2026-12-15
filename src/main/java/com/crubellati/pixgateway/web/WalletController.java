package com.crubellati.pixgateway.web;

import com.crubellati.pixgateway.common.PageResponse;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.service.IdempotencyService;
import com.crubellati.pixgateway.service.WalletService;
import com.crubellati.pixgateway.web.dto.LedgerEntryResponse;
import com.crubellati.pixgateway.web.dto.PayoutRequest;
import com.crubellati.pixgateway.web.dto.PayoutResponse;
import com.crubellati.pixgateway.web.dto.ReconciliationResponse;
import com.crubellati.pixgateway.web.dto.WalletResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/wallet")
@Tag(name = "Wallet", description = "Carteira do merchant: saldo, extrato (ledger) e saques Pix simulados")
@SecurityRequirement(name = "bearerAuth")
public class WalletController {

    private final WalletService walletService;
    private final IdempotencyService idempotencyService;

    public WalletController(WalletService walletService, IdempotencyService idempotencyService) {
        this.walletService = walletService;
        this.idempotencyService = idempotencyService;
    }

    @GetMapping
    @Operation(summary = "Saldo atual da carteira")
    public WalletResponse wallet(@AuthenticationPrincipal AuthPrincipal principal) {
        return walletService.getWallet(principal);
    }

    @GetMapping("/ledger")
    @Operation(summary = "Extrato da carteira (lançamentos contábeis)")
    public PageResponse<LedgerEntryResponse> ledger(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return walletService.listLedger(principal, page, size);
    }

    @GetMapping("/reconciliation")
    @Operation(summary = "Conciliação contábil: saldo da carteira x soma assinada dos lançamentos do ledger")
    public ReconciliationResponse reconciliation(@AuthenticationPrincipal AuthPrincipal principal) {
        return walletService.reconciliation(principal);
    }

    @PostMapping("/payouts")
    @Operation(summary = "Solicita um saque Pix simulado (debita a carteira; nunca permite saldo negativo)")
    public ResponseEntity<PayoutResponse> payout(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody PayoutRequest request) {
        String fingerprint = "POST /api/v1/wallet/payouts|" + request.amountCents();
        IdempotencyService.IdempotentResult<PayoutResponse> outcome = idempotencyService.execute(
                principal.merchantId(), idempotencyKey, fingerprint, PayoutResponse.class,
                () -> new IdempotencyService.ApiResult<>(HttpStatus.CREATED, walletService.payout(principal, request.amountCents())));
        return ResponseEntity.status(outcome.status())
                .header("Idempotent-Replayed", String.valueOf(outcome.replayed()))
                .body(outcome.body());
    }
}
