package dev.tpay.ledger.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.tpay.ledger.config.AppProperties;
import dev.tpay.ledger.service.FraudService;
import dev.tpay.ledger.service.LedgerService;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Async post-processing of completed transactions: anti-fraud velocity check for TRANSFERs and
 * category cashback for PAYMENTs. The dedup marker and every resulting ledger write share one DB transaction,
 * so a redelivered message is a no-op and a crash mid-way leaves nothing half-done.
 */
@Component
public class TransactionEventProcessor {

    private static final Logger log = LoggerFactory.getLogger(TransactionEventProcessor.class);

    private final ObjectMapper mapper;
    private final JdbcTemplate jdbc;
    private final LedgerService ledger;
    private final FraudService fraud;
    private final AppProperties props;
    private final MeterRegistry meters;

    public TransactionEventProcessor(ObjectMapper mapper, JdbcTemplate jdbc, LedgerService ledger,
                                     FraudService fraud, AppProperties props, MeterRegistry meters) {
        this.mapper = mapper;
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.fraud = fraud;
        this.props = props;
        this.meters = meters;
    }

    @Transactional
    public void process(String json) {
        TransactionEvent event;
        try {
            event = mapper.readValue(json, TransactionEvent.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Malformed transaction event", e);
        }

        int inserted = jdbc.update(
                "INSERT INTO processed_events (event_id) VALUES (?) ON CONFLICT DO NOTHING", event.eventId());
        if (inserted == 0) {
            log.debug("Event {} already processed, skipping", event.eventId());
            return;
        }

        switch (event.type()) {
            case "TRANSFER" -> checkVelocity(event);
            case "PAYMENT" -> creditCashback(event);
            default -> { /* TOP_UP and others need no post-processing */ }
        }
    }

    private void checkVelocity(TransactionEvent event) {
        Optional<Long> breach = fraud.recordTransfer(event.fromAccountId(), event.transactionId(), event.occurredAt());
        if (breach.isEmpty()) {
            return;
        }
        jdbc.update("UPDATE transactions SET status = 'FLAGGED' WHERE id = ?", event.transactionId());
        if (fraud.block(event.fromAccountId())) {
            String reason = "Velocity rule: %d transfers within %ds (limit %d). Sender blocked."
                    .formatted(breach.get(), fraud.windowSeconds(), fraud.maxTransfers());
            ledger.recordFraudAlert(event.fromAccountId(), event.initiatorUserId(), event.transactionId(),
                    event.amount(), reason);
            meters.counter("fraud.alerts").increment();
            log.warn("FRAUD ALERT account={} tx={} {}", event.fromAccountId(), event.transactionId(), reason);
        }
    }

    private void creditCashback(TransactionEvent event) {
        BigDecimal rate = props.cashback().rateFor(event.category());
        BigDecimal cashback = event.amount().multiply(rate).setScale(2, RoundingMode.DOWN);
        if (cashback.signum() <= 0) {
            return;
        }
        String pct = rate.movePointRight(2).stripTrailingZeros().toPlainString();
        ledger.cashback(event.transactionId(), event.initiatorUserId(), event.fromAccountId(), cashback,
                event.category(), pct + "% cashback for " + event.category());
    }
}
