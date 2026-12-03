package dev.tpay.ledger.messaging;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Payload of the {@code transactions.completed} topic. {@code eventId} equals the transaction id:
 * one event per transaction, which is also the consumer's deduplication key.
 */
public record TransactionEvent(
        UUID eventId,
        UUID transactionId,
        String type,
        BigDecimal amount,
        UUID fromAccountId,
        UUID toAccountId,
        UUID initiatorUserId,
        String category,
        Instant occurredAt) {
}
