package dev.tpay.ledger.outbox;

import dev.tpay.ledger.config.AppProperties;
import dev.tpay.ledger.domain.OutboxEvent;
import dev.tpay.ledger.repo.OutboxEventRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional-outbox relay. Rows are locked with FOR UPDATE SKIP LOCKED, sent synchronously (acks=all),
 * then marked PUBLISHED. A crash between "sent" and "marked" re-sends the event: delivery is at-least-once,
 * and the consumer deduplicates by event id.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxEventRepository repository;
    private final KafkaTemplate<String, String> kafka;
    private final AppProperties props;
    private final MeterRegistry meters;

    public OutboxPublisher(OutboxEventRepository repository, KafkaTemplate<String, String> kafka,
                           AppProperties props, MeterRegistry meters) {
        this.repository = repository;
        this.kafka = kafka;
        this.props = props;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:500}")
    @Transactional
    public void publishPending() {
        List<OutboxEvent> batch = repository.lockPending(props.outbox().batchSize());
        for (OutboxEvent event : batch) {
            try {
                kafka.send(event.getTopic(), event.getMessageKey(), event.getPayload()).get(10, TimeUnit.SECONDS);
                event.markPublished();
                meters.counter("outbox.published").increment();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException | TimeoutException e) {
                event.markFailedAttempt();
                meters.counter("outbox.failures").increment();
                log.warn("Outbox publish failed for event {} (attempt {}): {}", event.getId(), event.getAttempts(),
                        e.getMessage());
                return; // stop the batch: keep per-account ordering, retry on the next poll
            }
        }
    }
}
