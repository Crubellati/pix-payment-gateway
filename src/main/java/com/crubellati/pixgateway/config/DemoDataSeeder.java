package com.crubellati.pixgateway.config;

import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.domain.LedgerEntry;
import com.crubellati.pixgateway.domain.LedgerEntryType;
import com.crubellati.pixgateway.domain.Merchant;
import com.crubellati.pixgateway.domain.Role;
import com.crubellati.pixgateway.domain.Wallet;
import com.crubellati.pixgateway.domain.WebhookSubscription;
import com.crubellati.pixgateway.repository.LedgerEntryRepository;
import com.crubellati.pixgateway.repository.MerchantRepository;
import com.crubellati.pixgateway.repository.WalletRepository;
import com.crubellati.pixgateway.repository.WebhookSubscriptionRepository;
import com.crubellati.pixgateway.security.SecretCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

@Component
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true", matchIfMissing = true)
public class DemoDataSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);

    private final MerchantRepository merchantRepository;
    private final WalletRepository walletRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final WebhookSubscriptionRepository subscriptionRepository;
    private final PasswordEncoder passwordEncoder;
    private final SecretCipher secretCipher;
    private final AppProperties properties;
    private final Clock clock;

    public DemoDataSeeder(MerchantRepository merchantRepository,
                          WalletRepository walletRepository,
                          LedgerEntryRepository ledgerEntryRepository,
                          WebhookSubscriptionRepository subscriptionRepository,
                          PasswordEncoder passwordEncoder,
                          SecretCipher secretCipher,
                          AppProperties properties,
                          Clock clock) {
        this.merchantRepository = merchantRepository;
        this.walletRepository = walletRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.passwordEncoder = passwordEncoder;
        this.secretCipher = secretCipher;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        seed("Demo Store", "demo@pixgateway.dev", "demo1234", Role.MERCHANT, "demo@pixgateway.dev", 500_000L, true);
        seed("Admin", "admin@pixgateway.dev", "admin1234", Role.ADMIN, "admin@pixgateway.dev", 0L, false);
    }

    private void seed(String name, String email, String password, Role role, String pixKey,
                      long initialBalanceCents, boolean withWebhook) {
        if (merchantRepository.existsByEmailIgnoreCase(email)) {
            return;
        }
        Instant now = clock.instant();
        Merchant merchant = Merchant.create(name, email, passwordEncoder.encode(password), role, pixKey, now);
        merchantRepository.save(merchant);
        Wallet wallet = Wallet.create(merchant.getId(), initialBalanceCents, now);
        walletRepository.save(wallet);
        if (initialBalanceCents > 0) {
            ledgerEntryRepository.save(LedgerEntry.of(wallet, merchant.getId(), null,
                    LedgerEntryType.ADJUSTMENT_CREDIT, initialBalanceCents, initialBalanceCents,
                    "Initial demo balance", now));
        }
        if (withWebhook) {
            String plaintextSecret = "whsec_demo_" + HmacUtils.randomHex(12);
            WebhookSubscription subscription = WebhookSubscription.create(
                    merchant.getId(), properties.getDemo().getWebhookUrl(), secretCipher.encrypt(plaintextSecret), "*", now);
            subscriptionRepository.save(subscription);
            log.info("Demo webhook subscription created -> {} (secret: {})", properties.getDemo().getWebhookUrl(), plaintextSecret);
        }
        log.info("Seeded {} user: {} / {}", role, email, password);
    }
}
