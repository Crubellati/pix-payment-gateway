package com.crubellati.pixgateway;

import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.support.ApiTestClient;
import com.crubellati.pixgateway.support.LocalWebhookReceiver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Full end-to-end test against real infrastructure:
 * PostgreSQL (Flyway + JPA), Redis (idempotency store + rate limiter) and RabbitMQ (async queues + DLQ).
 * Skipped automatically when Docker is not available (e.g. local machine without Docker Desktop).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("docker")
@Testcontainers(disabledWithoutDocker = true)
class PixGatewayContainersIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("pixgateway")
            .withUsername("pix")
            .withPassword("pix");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @Container
    static final RabbitMQContainer RABBITMQ = new RabbitMQContainer("rabbitmq:3.13-management-alpine");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.rabbitmq.host", RABBITMQ::getHost);
        registry.add("spring.rabbitmq.port", () -> RABBITMQ.getMappedPort(5672));
        registry.add("spring.rabbitmq.username", RABBITMQ::getAdminUsername);
        registry.add("spring.rabbitmq.password", RABBITMQ::getAdminPassword);
        registry.add("app.demo.webhook-url", () -> "http://127.0.0.1:1/unreachable");
        registry.add("app.outbox.poll-interval-ms", () -> "150");
        registry.add("app.webhooks.retry-scheduler-interval-ms", () -> "150");
        registry.add("app.webhooks.retry-base-delay", () -> "200ms");
        registry.add("app.webhooks.retry-max-delay", () -> "800ms");
        registry.add("app.webhooks.max-attempts", () -> "3");
        registry.add("app.webhooks.visibility-timeout", () -> "5s");
        registry.add("app.rate-limit.capacity", () -> "100000");
        registry.add("app.rate-limit.auth-capacity", () -> "100000");
        registry.add("app.charges.expiry-interval-ms", () -> "600000");
        // Fail fast if containers stop before the JVM shutdown hook closes the Spring context
        registry.add("spring.datasource.hikari.connection-timeout", () -> "1500");
        registry.add("spring.datasource.hikari.validation-timeout", () -> "1000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void fullPaymentFlowRunsOnPostgresRedisAndRabbitMq() throws Exception {
        ApiTestClient client = new ApiTestClient(objectMapper, port);
        ResponseEntity<String> health = client.get("/actuator/health", null);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(client.json(health).get("status").asText()).isEqualTo("UP");

        ApiTestClient.AuthSession auth = client.registerAndLogin("containers");

        // API key lifecycle on real PostgreSQL (V3 + V4 migrations): create a scoped key, authenticate
        // with X-API-Key, verify scope enforcement and revoke
        ResponseEntity<String> apiKeyResponse = client.postJson("/api/v1/api-keys", auth.token(), null,
                "{\"name\":\"containers-it\",\"scopes\":[\"wallet:read\"]}");
        assertThat(apiKeyResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode apiKeyJson = client.json(apiKeyResponse);
        String rawApiKey = apiKeyJson.get("apiKey").asText();
        assertThat(rawApiKey).startsWith("pixk_");
        assertThat(client.getWithApiKey("/api/v1/wallet", rawApiKey).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> denied = client.postJsonWithApiKey("/api/v1/charges", rawApiKey,
                "it-denied-" + UUID.randomUUID(), "{\"amountCents\":100}");
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(client.json(denied).get("code").asText()).isEqualTo("INSUFFICIENT_SCOPE");
        assertThat(client.delete("/api/v1/api-keys/" + apiKeyJson.get("id").asText(), auth.token()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(client.getWithApiKey("/api/v1/wallet", rawApiKey).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        try (LocalWebhookReceiver receiver = new LocalWebhookReceiver(200)) {
            ResponseEntity<String> subscription = client.postJson("/api/v1/webhooks/subscriptions", auth.token(), null,
                    "{\"url\":\"" + receiver.url() + "\",\"events\":[\"charge.paid\",\"charge.refunded\"]}");
            assertThat(subscription.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            String secret = client.json(subscription).get("secret").asText();

            // Idempotent charge creation backed by Redis + PostgreSQL
            String idempotencyKey = "it-charge-" + UUID.randomUUID();
            String body = "{\"amountCents\":9900,\"description\":\"Docker integration test\"}";
            ResponseEntity<String> first = client.postJson("/api/v1/charges", auth.token(), idempotencyKey, body);
            assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            JsonNode charge = client.json(first);
            String txid = charge.get("txid").asText();

            ResponseEntity<String> replay = client.postJson("/api/v1/charges", auth.token(), idempotencyKey, body);
            assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
            assertThat(client.json(replay).get("txid").asText()).isEqualTo(txid);

            // Forged PSP webhook is rejected before touching any queue
            String forged = client.toJson(new com.crubellati.pixgateway.service.PspWebhookPayload(
                    UUID.randomUUID().toString(), "pix.payment.confirmed", txid,
                    "E" + UUID.randomUUID().toString().replace("-", "").toUpperCase(), 9900L, java.time.Instant.now()));
            ResponseEntity<String> rejected = client.postRawPspWebhook("/api/v1/psp/webhooks", forged,
                    "sha256=" + HmacUtils.hmacSha256Hex("wrong-secret", "x"), String.valueOf(java.time.Instant.now().getEpochSecond()));
            assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

            // PSP webhook -> RabbitMQ queue -> async settlement -> outbox -> RabbitMQ -> signed webhook
            ResponseEntity<String> paid = client.postJson("/api/v1/demo/psp/" + txid + "/pay", auth.token(), null, "");
            assertThat(paid.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                    assertThat(client.json(client.get("/api/v1/charges/" + txid, auth.token())).get("status").asText())
                            .isEqualTo("PAID"));
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                JsonNode wallet = client.json(client.get("/api/v1/wallet", auth.token()));
                assertThat(wallet.get("balanceCents").asLong()).isEqualTo(9900L);
            });
            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                    assertThat(receiver.received()).hasSize(1));
            LocalWebhookReceiver.ReceivedWebhook delivered = receiver.received().getFirst();
            assertThat(delivered.headers().get("x-pix-event")).isEqualTo("charge.paid");
            assertThat(HmacUtils.verifySha256Header(secret,
                    delivered.headers().get("x-pix-timestamp") + "." + delivered.body(),
                    delivered.headers().get("x-pix-signature"))).isTrue();

            // Partial refund + charge.refunded webhook (also exercises the V2 Flyway migration on PostgreSQL)
            ResponseEntity<String> partialRefund = client.postJson("/api/v1/charges/" + txid + "/refund", auth.token(),
                    "it-refund-partial-" + UUID.randomUUID(), "{\"amountCents\":4900}");
            assertThat(partialRefund.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode partialJson = client.json(partialRefund);
            assertThat(partialJson.get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
            assertThat(partialJson.get("refundedAmountCents").asLong()).isEqualTo(4900L);
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                JsonNode wallet = client.json(client.get("/api/v1/wallet", auth.token()));
                assertThat(wallet.get("balanceCents").asLong()).isEqualTo(5000L);
            });

            // Refund the remaining amount -> fully REFUNDED
            ResponseEntity<String> remainingRefund = client.postJson("/api/v1/charges/" + txid + "/refund", auth.token(),
                    "it-refund-rest-" + UUID.randomUUID(), "{\"amountCents\":5000}");
            assertThat(remainingRefund.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode remainingJson = client.json(remainingRefund);
            assertThat(remainingJson.get("status").asText()).isEqualTo("REFUNDED");
            assertThat(remainingJson.get("refundedAmountCents").asLong()).isEqualTo(9900L);
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                JsonNode wallet = client.json(client.get("/api/v1/wallet", auth.token()));
                assertThat(wallet.get("balanceCents").asLong()).isZero();
            });
            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                    assertThat(receiver.received()).hasSize(3));
            assertThat(receiver.received().get(1).headers().get("x-pix-event")).isEqualTo("charge.refunded");
            assertThat(receiver.received().get(2).headers().get("x-pix-event")).isEqualTo("charge.refunded");

            JsonNode reconciliation = client.json(client.get("/api/v1/wallet/reconciliation", auth.token()));
            assertThat(reconciliation.get("consistent").asBoolean()).isTrue();
            assertThat(reconciliation.get("walletBalanceCents").asLong()).isZero();
            assertThat(reconciliation.get("ledgerBalanceCents").asLong()).isZero();

            JsonNode stats = client.json(client.get("/api/v1/webhooks/deliveries/stats", auth.token()));
            assertThat(stats.get("total").asLong()).isEqualTo(3L);
            assertThat(stats.get("delivered").asLong()).isEqualTo(3L);
            assertThat(stats.get("successRate").asDouble()).isEqualTo(1.0);

            ResponseEntity<byte[]> qrCode = client.getBinary("/api/v1/charges/" + txid + "/qrcode?size=200", auth.token());
            assertThat(qrCode.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(qrCode.getBody()).isNotNull();
            assertThat(qrCode.getBody().length).isGreaterThan(500);
            assertThat(qrCode.getBody()).startsWith((byte) 0x89, (byte) 0x50, (byte) 0x4E, (byte) 0x47);
        }
    }
}
