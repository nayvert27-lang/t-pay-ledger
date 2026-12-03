package dev.tpay.ledger.web.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** One row of the account feed. {@code direction} / {@code balanceAfter} are null for FRAUD_ALERT rows. */
public record FeedItem(UUID transactionId, String type, String status, String direction, BigDecimal amount,
                       BigDecimal balanceAfter, String counterparty, String description, String category,
                       Instant createdAt) {
}
