package dev.tpay.ledger.web.dto;

import dev.tpay.ledger.domain.Account;
import java.math.BigDecimal;
import java.util.UUID;

public record AccountResponse(UUID id, String accountNumber, String name, String type, String category,
                              String currency, BigDecimal balance) {

    public static AccountResponse from(Account a) {
        return new AccountResponse(a.getId(), a.getAccountNumber(), a.getName(), a.getType().name(),
                a.getCategory() == null ? null : a.getCategory().name(), a.getCurrency(), a.getBalance());
    }
}
