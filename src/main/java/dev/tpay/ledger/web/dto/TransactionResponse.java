package dev.tpay.ledger.web.dto;

import dev.tpay.ledger.domain.LedgerTransaction;
import dev.tpay.ledger.service.LedgerService.PostingResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record TransactionResponse(UUID id, String type, String status, BigDecimal amount, String category,
                                  String description, BigDecimal balanceAfter, String idempotencyKey,
                                  boolean duplicate, Instant createdAt) {

    public static TransactionResponse from(PostingResult r) {
        LedgerTransaction t = r.transaction();
        return new TransactionResponse(t.getId(), t.getType().name(), t.getStatus().name(), t.getAmount(),
                t.getCategory(), t.getDescription(), r.balanceAfter(), t.getIdempotencyKey(), r.replayed(),
                t.getCreatedAt());
    }
}
