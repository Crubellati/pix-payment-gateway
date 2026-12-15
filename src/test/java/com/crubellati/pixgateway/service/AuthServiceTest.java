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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    private MerchantRepository merchantRepository;
    private WalletRepository walletRepository;
    private PasswordEncoder passwordEncoder;
    private AuthenticatedMerchant jwtService;
    private AuthService service;

    @BeforeEach
    void setUp() {
        merchantRepository = mock(MerchantRepository.class);
        walletRepository = mock(WalletRepository.class);
        passwordEncoder = mock(PasswordEncoder.class);
        jwtService = mock(AuthenticatedMerchant.class);
        service = new AuthService(merchantRepository, walletRepository, passwordEncoder, jwtService,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void registerNormalizesEmailHashesPasswordAndCreatesEmptyWallet() {
        when(merchantRepository.existsByEmailIgnoreCase("loja@exemplo.com")).thenReturn(false);
        when(passwordEncoder.encode("password123")).thenReturn("hashed-password");

        MerchantResponse response = service.register(new RegisterRequest("  Loja do João  ", "  Loja@Exemplo.COM ", "password123", null));

        ArgumentCaptor<Merchant> merchantCaptor = ArgumentCaptor.forClass(Merchant.class);
        verify(merchantRepository).saveAndFlush(merchantCaptor.capture());
        Merchant saved = merchantCaptor.getValue();
        assertThat(saved.getName()).isEqualTo("Loja do João");
        assertThat(saved.getEmail()).isEqualTo("loja@exemplo.com");
        assertThat(saved.getPasswordHash()).isEqualTo("hashed-password");
        assertThat(saved.getPasswordHash()).isNotEqualTo("password123");
        assertThat(saved.getRole()).isEqualTo(Role.MERCHANT);
        assertThat(saved.getPixKey()).isEqualTo("loja@exemplo.com");
        assertThat(saved.getCreatedAt()).isEqualTo(NOW);

        ArgumentCaptor<Wallet> walletCaptor = ArgumentCaptor.forClass(Wallet.class);
        verify(walletRepository).save(walletCaptor.capture());
        assertThat(walletCaptor.getValue().getMerchantId()).isEqualTo(saved.getId());
        assertThat(walletCaptor.getValue().getBalanceCents()).isZero();

        assertThat(response.id()).isEqualTo(saved.getId());
        assertThat(response.email()).isEqualTo("loja@exemplo.com");
        assertThat(response.role()).isEqualTo(Role.MERCHANT);
    }

    @Test
    void registerKeepsProvidedPixKey() {
        when(merchantRepository.existsByEmailIgnoreCase("loja@exemplo.com")).thenReturn(false);
        when(passwordEncoder.encode(anyString())).thenReturn("hash");

        service.register(new RegisterRequest("Loja", "loja@exemplo.com", "password123", " 12345678901 "));

        ArgumentCaptor<Merchant> captor = ArgumentCaptor.forClass(Merchant.class);
        verify(merchantRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getPixKey()).isEqualTo("12345678901");
    }

    @Test
    void registerRejectsAlreadyExistingEmail() {
        when(merchantRepository.existsByEmailIgnoreCase("loja@exemplo.com")).thenReturn(true);

        assertThatThrownBy(() -> service.register(new RegisterRequest("Loja", "loja@exemplo.com", "password123", null)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ex.getCode()).isEqualTo("EMAIL_ALREADY_REGISTERED");
                });
        verify(merchantRepository, never()).saveAndFlush(any());
        verify(walletRepository, never()).save(any());
    }

    @Test
    void registerMapsConcurrentUniqueConstraintViolationToConflict() {
        when(merchantRepository.existsByEmailIgnoreCase("loja@exemplo.com")).thenReturn(false);
        when(passwordEncoder.encode(anyString())).thenReturn("hash");
        when(merchantRepository.saveAndFlush(any(Merchant.class)))
                .thenThrow(new DataIntegrityViolationException("uk_merchants_email"));

        assertThatThrownBy(() -> service.register(new RegisterRequest("Loja", "loja@exemplo.com", "password123", null)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ex.getCode()).isEqualTo("EMAIL_ALREADY_REGISTERED");
                });
        verify(walletRepository, never()).save(any());
    }

    @Test
    void loginReturnsJwtForValidCredentials() {
        Merchant merchant = Merchant.create("Loja", "loja@exemplo.com", "hash", Role.MERCHANT, "loja@exemplo.com", NOW);
        when(merchantRepository.findByEmailIgnoreCase("loja@exemplo.com")).thenReturn(Optional.of(merchant));
        when(passwordEncoder.matches("password123", "hash")).thenReturn(true);
        when(jwtService.generate(merchant)).thenReturn(
                new AuthenticatedMerchant.GeneratedToken("jwt-token", 3600, NOW.plusSeconds(3600)));

        LoginResponse response = service.login(new LoginRequest("Loja@Exemplo.com", "password123"));

        assertThat(response.accessToken()).isEqualTo("jwt-token");
        assertThat(response.tokenType()).isEqualTo("Bearer");
        assertThat(response.expiresInSeconds()).isEqualTo(3600);
        assertThat(response.merchant().id()).isEqualTo(merchant.getId());
    }

    @Test
    void loginRejectsUnknownEmailAndWrongPasswordWithSameError() {
        when(merchantRepository.findByEmailIgnoreCase("nao-existe@exemplo.com")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.login(new LoginRequest("nao-existe@exemplo.com", "password123")))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(ex.getCode()).isEqualTo("INVALID_CREDENTIALS");
                });

        Merchant merchant = Merchant.create("Loja", "loja@exemplo.com", "hash", Role.MERCHANT, "loja@exemplo.com", NOW);
        when(merchantRepository.findByEmailIgnoreCase("loja@exemplo.com")).thenReturn(Optional.of(merchant));
        when(passwordEncoder.matches("wrong-password", "hash")).thenReturn(false);
        assertThatThrownBy(() -> service.login(new LoginRequest("loja@exemplo.com", "wrong-password")))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(ex.getCode()).isEqualTo("INVALID_CREDENTIALS");
                });
        verify(jwtService, never()).generate(any());
    }

    @Test
    void meReturnsAuthenticatedMerchantOr404() {
        Merchant merchant = Merchant.create("Loja", "loja@exemplo.com", "hash", Role.MERCHANT, "loja@exemplo.com", NOW);
        AuthPrincipal principal = new AuthPrincipal(merchant.getId(), merchant.getEmail(), merchant.getName(), merchant.getRole());
        when(merchantRepository.findById(merchant.getId())).thenReturn(Optional.of(merchant));
        assertThat(service.me(principal).id()).isEqualTo(merchant.getId());

        UUID missingId = UUID.randomUUID();
        AuthPrincipal missing = new AuthPrincipal(missingId, "x@x.dev", "X", Role.MERCHANT);
        when(merchantRepository.findById(missingId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.me(missing))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }
}
