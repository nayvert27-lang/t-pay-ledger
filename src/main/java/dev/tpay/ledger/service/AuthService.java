package dev.tpay.ledger.service;

import dev.tpay.ledger.domain.Account;
import dev.tpay.ledger.domain.AccountType;
import dev.tpay.ledger.domain.AppUser;
import dev.tpay.ledger.error.ApiException;
import dev.tpay.ledger.repo.AccountRepository;
import dev.tpay.ledger.repo.UserRepository;
import dev.tpay.ledger.security.JwtService;
import dev.tpay.ledger.web.dto.AuthResponse;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    /** The TECH merchant account, claimed by the seeded "Merchant" demo user. */
    public static final UUID TECH_MERCHANT_ACCOUNT_ID = UUID.fromString("00000000-0000-0000-0000-000000000014");

    private final UserRepository users;
    private final AccountRepository accounts;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final JdbcTemplate jdbc;

    public AuthService(UserRepository users, AccountRepository accounts, PasswordEncoder encoder, JwtService jwt,
                       JdbcTemplate jdbc) {
        this.users = users;
        this.accounts = accounts;
        this.encoder = encoder;
        this.jwt = jwt;
        this.jdbc = jdbc;
    }

    @Transactional
    public AuthResponse register(String username, String password, String displayName) {
        AppUser user = createUser(username, password, displayName, false);
        Account account = createAccountFor(user);
        return toResponse(user, account);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(String username, String password) {
        AppUser user = users.findByUsernameIgnoreCase(username)
                .filter(u -> encoder.matches(password, u.getPasswordHash()))
                .orElseThrow(() -> new ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED,
                        "BAD_CREDENTIALS", "Invalid username or password"));
        return toResponse(user, accountOf(user));
    }

    /** One-click login for seeded demo users only. */
    @Transactional(readOnly = true)
    public AuthResponse demoLogin(String username) {
        AppUser user = users.findByUsernameIgnoreCase(username)
                .filter(AppUser::isDemo)
                .orElseThrow(() -> ApiException.notFound("No such demo user"));
        return toResponse(user, accountOf(user));
    }

    /** Seeding helper: a demo user with a regular RUB account. */
    @Transactional
    public AppUser createDemoUser(String username, String password, String displayName) {
        AppUser user = createUser(username, password, displayName, true);
        createAccountFor(user);
        return user;
    }

    /** Seeding helper: a demo user that owns the TECH merchant account (sees incoming merchant payments). */
    @Transactional
    public AppUser createDemoMerchantUser(String username, String password, String displayName) {
        AppUser user = createUser(username, password, displayName, true);
        Account tech = accounts.findById(TECH_MERCHANT_ACCOUNT_ID).orElseThrow();
        tech.setOwnerUserId(user.getId());
        tech.setName(displayName + " (TECH merchant)");
        accounts.save(tech);
        return user;
    }

    @Transactional(readOnly = true)
    public boolean exists(String username) {
        return users.existsByUsernameIgnoreCase(username);
    }

    private AppUser createUser(String username, String password, String displayName, boolean demo) {
        if (users.existsByUsernameIgnoreCase(username)) {
            throw ApiException.conflict("USERNAME_TAKEN", "Username is already taken");
        }
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setDisplayName(displayName == null || displayName.isBlank() ? username : displayName.trim());
        user.setPasswordHash(encoder.encode(password));
        user.setDemo(demo);
        try {
            return users.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {   // lost a registration race
            throw ApiException.conflict("USERNAME_TAKEN", "Username is already taken");
        }
    }

    private Account createAccountFor(AppUser user) {
        Long seq = jdbc.queryForObject("SELECT nextval('account_number_seq')", Long.class);
        Account account = new Account();
        account.setOwnerUserId(user.getId());
        account.setType(AccountType.USER);
        account.setAccountNumber("40817810%012d".formatted(seq));
        account.setName(user.getDisplayName());
        return accounts.save(account);
    }

    private Account accountOf(AppUser user) {
        return accounts.findByOwnerUserId(user.getId())
                .orElseThrow(() -> ApiException.notFound("Account not found for user"));
    }

    private AuthResponse toResponse(AppUser user, Account account) {
        return new AuthResponse(jwt.issue(user.getId(), user.getUsername()), user.getUsername(),
                user.getDisplayName(), account.getId(), account.getAccountNumber());
    }
}
