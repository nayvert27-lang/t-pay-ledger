package dev.tpay.ledger.service;

import dev.tpay.ledger.config.AppProperties;
import dev.tpay.ledger.error.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Velocity anti-fraud rule backed by Redis.
 * <ul>
 *   <li>{@code fraud:velocity:<account>}: sorted set of recent transfer ids scored by event time (sliding window)</li>
 *   <li>{@code fraud:block:<account>}: present (with TTL) while the account is blocked</li>
 * </ul>
 */
@Service
public class FraudService {

    private final StringRedisTemplate redis;
    private final AppProperties.Fraud config;
    private final MeterRegistry meters;

    public FraudService(StringRedisTemplate redis, AppProperties props, MeterRegistry meters) {
        this.redis = redis;
        this.config = props.fraud();
        this.meters = meters;
    }

    /** Pre-trade check at the API edge: blocked senders get HTTP 423. */
    public void assertNotBlocked(UUID accountId) {
        Long ttl = redis.getExpire(blockKey(accountId));
        if (ttl != null && ttl > 0) {
            throw ApiException.blocked(ttl);
        }
    }

    /**
     * Registers a transfer in the sliding window.
     *
     * @return the number of transfers inside the window if it exceeds the limit, otherwise empty
     */
    public Optional<Long> recordTransfer(UUID accountId, UUID transactionId, Instant occurredAt) {
        String key = "fraud:velocity:" + accountId;
        long ts = occurredAt.toEpochMilli();
        redis.opsForZSet().add(key, transactionId.toString(), ts);                       // member = tx id => replay-safe
        redis.opsForZSet().removeRangeByScore(key, Double.NEGATIVE_INFINITY, ts - config.windowSeconds() * 1000.0);
        redis.expire(key, Duration.ofSeconds(config.windowSeconds() + (long) config.blockSeconds()));
        Long size = redis.opsForZSet().zCard(key);
        return size != null && size > config.maxTransfers() ? Optional.of(size) : Optional.empty();
    }

    /** @return true only for the call that actually started the block (so one breach raises one alert). */
    public boolean block(UUID accountId) {
        Boolean created = redis.opsForValue().setIfAbsent(blockKey(accountId), "1",
                Duration.ofSeconds(config.blockSeconds()));
        boolean first = Boolean.TRUE.equals(created);
        if (first) {
            meters.counter("fraud.accounts.blocked").increment();
        }
        return first;
    }

    public int maxTransfers() {
        return config.maxTransfers();
    }

    public int windowSeconds() {
        return config.windowSeconds();
    }

    private static String blockKey(UUID accountId) {
        return "fraud:block:" + accountId;
    }
}
