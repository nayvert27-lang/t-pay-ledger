package dev.tpay.ledger.config;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(Jwt jwt, Idempotency idempotency, Outbox outbox, Fraud fraud, Cashback cashback, Demo demo) {

    public record Jwt(String secret, long ttlMinutes) {}

    public record Idempotency(long ttlHours) {}

    public record Outbox(String topic, long pollIntervalMs, int batchSize) {}

    public record Fraud(int maxTransfers, int windowSeconds, int blockSeconds) {}

    public record Cashback(BigDecimal defaultRate, Map<String, BigDecimal> rates) {
        public Cashback {
            rates = rates == null ? Map.of()
                    : rates.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                            e -> e.getKey().toUpperCase(Locale.ROOT), Map.Entry::getValue));
        }

        public BigDecimal rateFor(String category) {
            return category == null ? defaultRate : rates.getOrDefault(category.toUpperCase(Locale.ROOT), defaultRate);
        }
    }

    public record Demo(boolean enabled) {}
}
