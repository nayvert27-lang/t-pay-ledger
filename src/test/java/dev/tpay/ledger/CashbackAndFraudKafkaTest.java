package dev.tpay.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/** End to end: HTTP -> ledger tx + outbox row -> poller -> Kafka -> consumer -> cashback / fraud alert. */
class CashbackAndFraudKafkaTest extends AbstractIntegrationTest {

    @Test
    void paymentsEarnCategoryCashbackViaKafka() throws Exception {
        TestUser user = newUser("cash", "10000.00");

        assertThat(pay(user, "SUPERMARKETS", "1000.00").getStatusCode().value()).isEqualTo(201);
        // Synchronously: only the payment is posted. Cashback arrives later, asynchronously.
        assertThat(balanceOf(user.accountId())).isIn(new BigDecimal("9000.00"), new BigDecimal("9050.00"));

        await().atMost(Duration.ofSeconds(45)).untilAsserted(() ->
                assertThat(balanceOf(user.accountId())).isEqualByComparingTo("9050.00"));   // +5% of 1000

        assertThat(pay(user, "TAXI", "200.00").getStatusCode().value()).isEqualTo(201);      // +5% = 10.00
        assertThat(pay(user, "CAFES", "300.00").getStatusCode().value()).isEqualTo(201);     // +1% = 3.00
        assertThat(pay(user, "TECH", "500.00").getStatusCode().value()).isEqualTo(201);      // +1% = 5.00

        // 10000 -1000 +50 -200 +10 -300 +3 -500 +5 = 8068
        await().atMost(Duration.ofSeconds(45)).untilAsserted(() ->
                assertThat(balanceOf(user.accountId())).isEqualByComparingTo("8068.00"));

        JsonNode feed = json(get("/api/v1/accounts/" + user.accountId() + "/transactions?size=50", user.token()));
        long cashbackCredits = 0;
        BigDecimal cashbackTotal = BigDecimal.ZERO;
        for (JsonNode item : feed.get("items")) {
            if ("CASHBACK".equals(item.get("type").asText())) {
                assertThat(item.get("direction").asText()).isEqualTo("CREDIT");   // a separate CREDIT ledger entry
                cashbackCredits++;
                cashbackTotal = cashbackTotal.add(new BigDecimal(item.get("amount").asText()));
            }
        }
        assertThat(cashbackCredits).isEqualTo(4);
        assertThat(cashbackTotal).isEqualByComparingTo("68.00");

        // The outbox drains completely: every event reached Kafka.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("select count(*) from outbox_events where status = 'PENDING'", Long.class)).isZero());
        assertLedgerInvariants();
    }

    @Test
    void cashbackIsGrantedExactlyOncePerPayment() throws Exception {
        TestUser user = newUser("once", "1000.00");
        pay(user, "SUPERMARKETS", "100.00");
        await().atMost(Duration.ofSeconds(45)).untilAsserted(() ->
                assertThat(balanceOf(user.accountId())).isEqualByComparingTo("905.00"));

        // Simulate Kafka redelivery of the same event: the consumer must treat it as a no-op.
        UUID paymentId = jdbc.queryForObject(
                "select id from transactions where type = 'PAYMENT' and initiator_id = ?", UUID.class, user.userId());
        String payload = jdbc.queryForObject("select payload from outbox_events where aggregate_id = ?", String.class, paymentId);
        jdbc.update("insert into outbox_events (id, aggregate_id, event_type, topic, message_key, payload) values (?,?,?,?,?,?)",
                UUID.randomUUID(), paymentId, "TransactionCompleted", "transactions.completed", user.accountId().toString(), payload);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("select count(*) from outbox_events where status = 'PENDING'", Long.class)).isZero());
        Thread.sleep(2000);   // give the consumer time to (not) act on the duplicate
        assertThat(balanceOf(user.accountId())).isEqualByComparingTo("905.00");
        assertThat(jdbc.queryForObject("select count(*) from transactions where type = 'CASHBACK' and initiator_id = ?",
                Long.class, user.userId())).isEqualTo(1L);
    }

    @Test
    void velocityRuleFlagsAndBlocksSenderAfterMoreThanFiveTransfersInAMinute() throws Exception {
        TestUser sender = newUser("fraud_s", "1000.00");
        TestUser receiver = newUser("fraud_r", null);

        for (int i = 0; i < 6; i++) {   // the 6th transfer is the one that exceeds "5 in 60 s"
            ResponseEntity<String> res = post("/api/v1/transfers", sender.token(), UUID.randomUUID().toString(),
                    Map.of("toAccountNumber", receiver.accountNumber(), "amount", new BigDecimal("1.00")));
            assertThat(res.getStatusCode().value()).isEqualTo(201);
        }

        await().atMost(Duration.ofSeconds(45)).untilAsserted(() -> {
            JsonNode feed = json(get("/api/v1/accounts/" + sender.accountId() + "/transactions?size=50", sender.token()));
            boolean hasAlert = false;
            for (JsonNode item : feed.get("items")) {
                hasAlert |= "FRAUD_ALERT".equals(item.get("type").asText());
            }
            assertThat(hasAlert).as("FRAUD_ALERT row in the feed").isTrue();
        });

        assertThat(jdbc.queryForObject("select count(*) from transactions where status = 'FLAGGED' and from_account_id = ?",
                Long.class, sender.accountId())).isGreaterThanOrEqualTo(1L);

        ResponseEntity<String> blocked = post("/api/v1/transfers", sender.token(), UUID.randomUUID().toString(),
                Map.of("toAccountNumber", receiver.accountNumber(), "amount", new BigDecimal("1.00")));
        assertThat(blocked.getStatusCode().value()).isEqualTo(423);
        assertThat(json(blocked).get("error").asText()).isEqualTo("ACCOUNT_BLOCKED");

        // Five transfers or fewer are never flagged.
        TestUser calm = newUser("fraud_calm", "100.00");
        for (int i = 0; i < 5; i++) {
            assertThat(post("/api/v1/transfers", calm.token(), UUID.randomUUID().toString(),
                    Map.of("toAccountNumber", receiver.accountNumber(), "amount", new BigDecimal("1.00")))
                    .getStatusCode().value()).isEqualTo(201);
        }
        Thread.sleep(3000);
        assertThat(jdbc.queryForObject("select count(*) from transactions where type = 'FRAUD_ALERT' and from_account_id = ?",
                Long.class, calm.accountId())).isZero();
        assertLedgerInvariants();
    }

    private ResponseEntity<String> pay(TestUser user, String category, String amount) {
        return post("/api/v1/payments", user.token(), UUID.randomUUID().toString(),
                Map.of("category", category, "amount", new BigDecimal(amount)));
    }
}
