package dev.tpay.ledger.web;

import dev.tpay.ledger.domain.Account;
import dev.tpay.ledger.error.ApiException;
import dev.tpay.ledger.repo.AccountRepository;
import dev.tpay.ledger.security.AuthPrincipal;
import dev.tpay.ledger.service.FraudService;
import dev.tpay.ledger.service.LedgerService;
import dev.tpay.ledger.web.dto.PaymentRequest;
import dev.tpay.ledger.web.dto.TransactionResponse;
import dev.tpay.ledger.web.dto.TransferRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** P2P transfers and merchant payments. Both are pre-checked against the anti-fraud block list. */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "Payments")
public class TransferController {

    private final AccountRepository accounts;
    private final LedgerService ledger;
    private final FraudService fraud;

    public TransferController(AccountRepository accounts, LedgerService ledger, FraudService fraud) {
        this.accounts = accounts;
        this.ledger = ledger;
        this.fraud = fraud;
    }

    @PostMapping("/transfers")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "P2P transfer to another account number (423 while blocked by the velocity rule)")
    @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, description = "Makes retries exactly-once")
    public TransactionResponse transfer(@AuthenticationPrincipal AuthPrincipal principal,
                                        @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                        @Valid @RequestBody TransferRequest request) {
        Account from = accountOf(principal);
        fraud.assertNotBlocked(from.getId());
        return TransactionResponse.from(ledger.transfer(principal.userId(), from.getId(), request.toAccountNumber(),
                request.amount(), request.description(), key));
    }

    @PostMapping("/payments")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Pay a merchant category; cashback is credited asynchronously "
            + "(5% SUPERMARKETS/TAXI, 1% otherwise)")
    @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, description = "Makes retries exactly-once")
    public TransactionResponse pay(@AuthenticationPrincipal AuthPrincipal principal,
                                   @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                   @Valid @RequestBody PaymentRequest request) {
        Account from = accountOf(principal);
        fraud.assertNotBlocked(from.getId());
        return TransactionResponse.from(ledger.pay(principal.userId(), from.getId(), request.category(),
                request.amount(), request.description(), key));
    }

    private Account accountOf(AuthPrincipal principal) {
        return accounts.findByOwnerUserId(principal.userId())
                .orElseThrow(() -> ApiException.notFound("Account not found"));
    }
}
