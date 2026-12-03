package dev.tpay.ledger.messaging;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class TransactionEventConsumer {

    private final TransactionEventProcessor processor;

    public TransactionEventConsumer(TransactionEventProcessor processor) {
        this.processor = processor;
    }

    /** Failures bubble up to the container's DefaultErrorHandler: 3 retries, then the .DLT topic. */
    @KafkaListener(topics = "${app.outbox.topic}")
    public void onTransactionCompleted(ConsumerRecord<String, String> record) {
        processor.process(record.value());
    }
}
