package dev.tpay.ledger.web;

import dev.tpay.ledger.domain.Account;
import dev.tpay.ledger.error.ApiException;
import dev.tpay.ledger.repo.AccountRepository;
import dev.tpay.ledger.security.AuthPrincipal;
import dev.tpay.ledger.service.LedgerService;
import dev.tpay.ledger.service.TransactionHistoryService;
import dev.tpay.ledger.web.dto.AccountResponse;
import dev.tpay.ledger.web.dto.FeedItem;
import dev.tpay.ledger.web.dto.PageResponse;
import dev.tpay.ledger.web.dto.RecipientResponse;
import dev.tpay.ledger.web.dto.TopUpRequest;
import dev.tpay.ledger.web.dto.TransactionResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/accounts")
@Tag(name = "Accounts")
public class AccountController {

    private final AccountRepository accounts;
    private final LedgerService ledger;
    private final TransactionHistoryService history;

    public AccountController(AccountRepository accounts, LedgerService ledger, TransactionHistoryService history) {
        this.accounts = accounts;
        this.ledger = ledger;
        this.history = history;
    }

    @GetMapping("/me")
    @Operation(summary = "The caller's account and current balance")
    public AccountResponse me(@AuthenticationPrincipal AuthPrincipal principal) {
        return AccountResponse.from(accountOf(principal));
    }

    @GetMapping("/recipients")
    @Operation(summary = "Demo directory of other seeded users (name + account number) for the transfer form")
    public List<RecipientResponse> recipients(@AuthenticationPrincipal AuthPrincipal principal) {
        return accounts.findDemoRecipients(principal.userId()).stream()
                .map(a -> new RecipientResponse(a.getName(), a.getAccountNumber())).toList();
    }

    @PostMapping("/top-up")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Top up the caller's account (simulated card top-up)")
    @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, description = "Makes retries exactly-once")
    public TransactionResponse topUp(@AuthenticationPrincipal AuthPrincipal principal,
                                     @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                     @Valid @RequestBody TopUpRequest request) {
        Account account = accountOf(principal);
        return TransactionResponse.from(ledger.topUp(principal.userId(), account.getId(), request.amount(), key));
    }

    @GetMapping("/{id}/transactions")
    @Operation(summary = "Paginated ledger feed (entries + fraud alerts), newest first. Only the owner may read it.")
    public PageResponse<FeedItem> transactions(@AuthenticationPrincipal AuthPrincipal principal,
                                               @PathVariable UUID id,
                                               @RequestParam(defaultValue = "0") int page,
                                               @RequestParam(defaultValue = "20") int size) {
        Account account = accounts.findById(id).orElseThrow(() -> ApiException.notFound("Account not found"));
        if (!principal.userId().equals(account.getOwnerUserId())) {
            throw ApiException.forbidden("You can only read your own account history");
        }
        return history.history(id, page, size);
    }

    private Account accountOf(AuthPrincipal principal) {
        return accounts.findByOwnerUserId(principal.userId())
                .orElseThrow(() -> ApiException.notFound("Account not found"));
    }
}
