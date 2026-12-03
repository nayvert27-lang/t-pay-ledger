package dev.tpay.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;

/**
 * Real PostgreSQL + Redis + Kafka for every test. Containers are started once per JVM (singleton pattern) and all
 * test classes share one Spring context, so there is exactly one Kafka consumer group member.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.demo.enabled=false", "app.outbox.poll-interval-ms=200"})
abstract class AbstractIntegrationTest {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    static {
        Startables.deepStart(POSTGRES, REDIS, KAFKA).join();
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @Autowired protected TestRestTemplate rest;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ObjectMapper mapper;

    protected record TestUser(UUID userId, UUID accountId, String accountNumber, String token) {}

    /** Registers through the real HTTP API; optionally funds the account through the real top-up endpoint. */
    protected TestUser newUser(String prefix, String initialBalance) throws Exception {
        String username = prefix + "_" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<String> res = rest.postForEntity("/api/v1/auth/register",
                Map.of("username", username, "password", "password123", "displayName", username), String.class);
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        JsonNode json = mapper.readTree(res.getBody());
        UUID accountId = UUID.fromString(json.get("accountId").asText());
        UUID userId = jdbc.queryForObject("select owner_user_id from accounts where id = ?", UUID.class, accountId);
        TestUser user = new TestUser(userId, accountId, json.get("accountNumber").asText(), json.get("token").asText());
        if (initialBalance != null) {
            ResponseEntity<String> topUp = post("/api/v1/accounts/top-up", user.token(), UUID.randomUUID().toString(),
                    Map.of("amount", new BigDecimal(initialBalance)));
            assertThat(topUp.getStatusCode().value()).isEqualTo(201);
        }
        return user;
    }

    protected ResponseEntity<String> post(String path, String token, String idempotencyKey, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    protected ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    protected BigDecimal balanceOf(UUID accountId) {
        return jdbc.queryForObject("select balance from accounts where id = ?", BigDecimal.class, accountId);
    }

    protected JsonNode json(ResponseEntity<String> response) throws Exception {
        return mapper.readTree(response.getBody());
    }

    /** Global ledger invariants that must hold after any workload. */
    protected void assertLedgerInvariants() {
        assertThat(jdbc.queryForObject(
                "select count(*) from accounts where type <> 'SYSTEM' and balance < 0", Long.class))
                .as("no customer or merchant account may be negative").isZero();

        assertThat(jdbc.queryForObject("select coalesce(sum(balance), 0) from accounts", BigDecimal.class))
                .as("money is only moved, never created: all balances sum to zero")
                .isEqualByComparingTo(BigDecimal.ZERO);

        assertThat(jdbc.queryForObject("""
                select count(*) from (
                  select transaction_id from ledger_entries group by transaction_id
                  having sum(case when direction = 'DEBIT' then amount else -amount end) <> 0) unbalanced
                """, Long.class)).as("every transaction has debits == credits").isZero();

        assertThat(jdbc.queryForObject("""
                select count(*) from accounts a
                 where a.balance <> coalesce((select sum(case when direction = 'CREDIT' then amount else -amount end)
                                                from ledger_entries where account_id = a.id), 0)
                """, Long.class)).as("every balance equals the sum of its ledger entries").isZero();
    }
}
