package dev.tpay.ledger.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
public class KafkaConfig {

    @Bean
    NewTopic transactionsCompletedTopic(AppProperties props) {
        return TopicBuilder.name(props.outbox().topic()).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic transactionsCompletedDlt(AppProperties props) {
        return TopicBuilder.name(props.outbox().topic() + ".DLT").partitions(3).replicas(1).build();
    }

    /** Retry a poison message 3 times (1s apart), then park it on the dead-letter topic instead of blocking the partition. */
    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> template) {
        return new DefaultErrorHandler(new DeadLetterPublishingRecoverer(template), new FixedBackOff(1000L, 3));
    }
}
