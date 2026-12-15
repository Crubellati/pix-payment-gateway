package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.domain.Merchant;
import com.crubellati.pixgateway.domain.Role;
import com.crubellati.pixgateway.domain.Wallet;
import com.crubellati.pixgateway.repository.MerchantRepository;
import com.crubellati.pixgateway.repository.WalletRepository;
import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.security.AuthenticatedMerchant;
import com.crubellati.pixgateway.web.dto.LoginRequest;
import com.crubellati.pixgateway.web.dto.LoginResponse;
import com.crubellati.pixgateway.web.dto.MerchantResponse;
import com.crubellati.pixgateway.web.dto.RegisterRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;

@Service
public class AuthService {

    private final MerchantRepository merchantRepository;
    private final WalletRepository walletRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticatedMerchant jwtService;
    private final Clock clock;

    public AuthService(MerchantRepository merchantRepository,
                       WalletRepository walletRepository,
                       PasswordEncoder passwordEncoder,
                       AuthenticatedMerchant jwtService,
                       Clock clock) {
        this.merchantRepository = merchantRepository;
        this.walletRepository = walletRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.clock = clock;
    }

    @Transactional
    public MerchantResponse register(RegisterRequest request) {
        String email = request.email().trim().toLowerCase(Locale.ROOT);
        if (merchantRepository.existsByEmailIgnoreCase(email)) {
            throw ApiException.conflict("EMAIL_ALREADY_REGISTERED", "E-mail is already registered");
        }
        Instant now = clock.instant();
        String pixKey = (request.pixKey() == null || request.pixKey().isBlank()) ? email : request.pixKey().trim();
        Merchant merchant = Merchant.create(
                request.name().trim(), email, passwordEncoder.encode(request.password()), Role.MERCHANT, pixKey, now);
        merchantRepository.save(merchant);
        walletRepository.save(Wallet.create(merchant.getId(), 0L, now));
        return MerchantResponse.from(merchant);
    }

    public LoginResponse login(LoginRequest request) {
        Merchant merchant = merchantRepository.findByEmailIgnoreCase(request.email().trim())
                .orElseThrow(() -> ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid e-mail or password"));
        if (!passwordEncoder.matches(request.password(), merchant.getPasswordHash())) {
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid e-mail or password");
        }
        AuthenticatedMerchant.GeneratedToken token = jwtService.generate(merchant);
        return new LoginResponse(token.token(), "Bearer", token.expiresInSeconds(), MerchantResponse.from(merchant));
    }

    public MerchantResponse me(AuthPrincipal principal) {
        Merchant merchant = merchantRepository.findById(principal.merchantId())
                .orElseThrow(() -> ApiException.notFound("MERCHANT_NOT_FOUND", "Merchant not found"));
        return MerchantResponse.from(merchant);
    }
}
