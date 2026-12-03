package dev.tpay.ledger.service;

import dev.tpay.ledger.domain.Account;
import dev.tpay.ledger.domain.AppUser;
import dev.tpay.ledger.repo.AccountRepository;
import java.math.BigDecimal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Seeds Alex, Maria and Merchant on startup (idempotent). Password for all three: {@value #PASSWORD}. */
@Component
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true")
public class DemoDataInitializer implements ApplicationRunner {

    public static final String PASSWORD = "demo1234";
    private static final Logger log = LoggerFactory.getLogger(DemoDataInitializer.class);

    private final AuthService auth;
    private final LedgerService ledger;
    private final AccountRepository accounts;

    public DemoDataInitializer(AuthService auth, LedgerService ledger, AccountRepository accounts) {
        this.auth = auth;
        this.ledger = ledger;
        this.accounts = accounts;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedUser("Alex", "50000.00");
        seedUser("Maria", "10000.00");
        if (!auth.exists("Merchant")) {
            AppUser merchant = auth.createDemoMerchantUser("Merchant", PASSWORD, "Merchant");
            log.info("Seeded demo user {}", merchant.getUsername());
        }
    }

    private void seedUser(String name, String startingBalance) {
        if (auth.exists(name)) {
            return;
        }
        AppUser user = auth.createDemoUser(name, PASSWORD, name);
        Account account = accounts.findByOwnerUserId(user.getId()).orElseThrow();
        ledger.topUp(user.getId(), account.getId(), new BigDecimal(startingBalance), "seed-" + name.toLowerCase());
        log.info("Seeded demo user {} with {} RUB", name, startingBalance);
    }
}
