package dev.tpay.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tpay.ledger.service.LedgerService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

class IdempotencyReplayTest extends AbstractIntegrationTest {

    @Autowired LedgerService ledger;

    @Test
    void retryWithSameKeyReplaysTheStoredResponse_andMovesMoneyOnce() throws Exception {
        TestUser alice = newUser("idem_a", "1000.00");
        TestUser bob = newUser("idem_b", null);
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("toAccountNumber", bob.accountNumber(), "amount", new BigDecimal("100.00"),
                "description", "rent");

        ResponseEntity<String> first = post("/api/v1/transfers", alice.token(), key, body);
        ResponseEntity<String> retry = post("/api/v1/transfers", alice.token(), key, body);

        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(first.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(json(retry)).isEqualTo(json(first));   // byte-for-byte the same payload, same transaction id

        assertThat(balanceOf(alice.accountId())).isEqualByComparingTo("900.00");
        assertThat(balanceOf(bob.accountId())).isEqualByComparingTo("100.00");
        assertThat(jdbc.queryForObject("select count(*) from transactions where initiator_id = ? and idempotency_key = ?",
                Long.class, alice.userId(), key)).isEqualTo(1L);
        assertLedgerInvariants();
    }

    @Test
    void sameKeyWithDifferentPayloadIsRejected() throws Exception {
        TestUser alice = newUser("idem_c", "1000.00");
        TestUser bob = newUser("idem_d", null);
        String key = UUID.randomUUID().toString();

        ResponseEntity<String> first = post("/api/v1/transfers", alice.token(), key,
                Map.of("toAccountNumber", bob.accountNumber(), "amount", new BigDecimal("50.00")));
        ResponseEntity<String> tampered = post("/api/v1/transfers", alice.token(), key,
                Map.of("toAccountNumber", bob.accountNumber(), "amount", new BigDecimal("500.00")));

        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(tampered.getStatusCode().value()).isEqualTo(422);
        assertThat(json(tampered).get("error").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(balanceOf(alice.accountId())).isEqualByComparingTo("950.00");
    }

    @Test
    void failedRequestsDoNotPinTheKey() throws Exception {
        TestUser alice = newUser("idem_e", "10.00");
        TestUser bob = newUser("idem_f", null);
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("toAccountNumber", bob.accountNumber(), "amount", new BigDecimal("40.00"));

        ResponseEntity<String> declined = post("/api/v1/transfers", alice.token(), key, body);
        assertThat(declined.getStatusCode().value()).isEqualTo(422);
        assertThat(json(declined).get("error").asText()).isEqualTo("INSUFFICIENT_FUNDS");

        post("/api/v1/accounts/top-up", alice.token(), UUID.randomUUID().toString(), Map.of("amount", 100));
        ResponseEntity<String> ok = post("/api/v1/transfers", alice.token(), key, body);   // same key, now succeeds
        assertThat(ok.getStatusCode().value()).isEqualTo(201);
        assertThat(balanceOf(bob.accountId())).isEqualByComparingTo("40.00");
    }

    @Test
    void tenParallelRequestsWithOneKeyPostExactlyOnce() throws Exception {
        TestUser alice = newUser("idem_g", "1000.00");
        TestUser bob = newUser("idem_h", null);
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("toAccountNumber", bob.accountNumber(), "amount", new BigDecimal("25.00"));

        int n = 10;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return post("/api/v1/transfers", alice.token(), key, body);
            }));
        }
        start.countDown();
        int created = 0;
        for (Future<ResponseEntity<String>> f : futures) {
            int status = f.get().getStatusCode().value();
            assertThat(status).as("201 (winner or replay) or 409 (still in progress)").isIn(201, 409);
            if (status == 201) {
                created++;
            }
        }
        pool.shutdownNow();

        assertThat(created).isGreaterThanOrEqualTo(1);
        assertThat(balanceOf(alice.accountId())).isEqualByComparingTo("975.00");
        assertThat(balanceOf(bob.accountId())).isEqualByComparingTo("25.00");
        assertThat(jdbc.queryForObject("select count(*) from transactions where initiator_id = ? and idempotency_key = ?",
                Long.class, alice.userId(), key)).isEqualTo(1L);
    }

    @Test
    void databaseLevelKeyAlsoPreventsDoublePostingWhenRedisIsBypassed() throws Exception {
        TestUser alice = newUser("idem_i", "500.00");
        TestUser bob = newUser("idem_j", null);

        var first = ledger.transfer(alice.userId(), alice.accountId(), bob.accountNumber(), new BigDecimal("10.00"), null, "k-1");
        var second = ledger.transfer(alice.userId(), alice.accountId(), bob.accountNumber(), new BigDecimal("10.00"), null, "k-1");

        assertThat(first.replayed()).isFalse();
        assertThat(second.replayed()).isTrue();
        assertThat(second.transaction().getId()).isEqualTo(first.transaction().getId());
        assertThat(balanceOf(alice.accountId())).isEqualByComparingTo("490.00");
    }

    @Test
    void protectedEndpointsRequireAuthentication() {
        ResponseEntity<String> res = rest.getForEntity("/api/v1/accounts/me", String.class);
        assertThat(res.getStatusCode().value()).isEqualTo(401);
        assertThat(rest.getForEntity("/", String.class).getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(rest.getForEntity("/v3/api-docs", String.class).getStatusCode().is2xxSuccessful()).isTrue();
    }

    @Test
    void historyIsOnlyReadableByTheOwner() throws Exception {
        TestUser alice = newUser("idem_k", "10.00");
        TestUser mallory = newUser("idem_l", null);
        ResponseEntity<String> res = get("/api/v1/accounts/" + alice.accountId() + "/transactions", mallory.token());
        assertThat(res.getStatusCode().value()).isEqualTo(403);
        JsonNode own = json(get("/api/v1/accounts/" + alice.accountId() + "/transactions", alice.token()));
        assertThat(own.get("total").asLong()).isEqualTo(1L);
    }
}
