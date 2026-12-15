package com.crubellati.pixgateway;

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

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.webhooks.max-attempts=5",
        "app.webhooks.retry-base-delay=80ms",
        "app.webhooks.retry-max-delay=200ms",
        "app.webhooks.circuit-breaker.minimum-number-of-calls=2",
        "app.webhooks.circuit-breaker.sliding-window-size=2",
        "app.webhooks.circuit-breaker.failure-rate-threshold=50",
        "app.webhooks.circuit-breaker.wait-duration-in-open-state=10m"
})
@ActiveProfiles("test")
class CircuitBreakerIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void circuitBreakerOpensAfterTwoFailuresAndStopsHammeringTheSubscriber() throws Exception {
        ApiTestClient client = new ApiTestClient(objectMapper, port);
        ApiTestClient.AuthSession auth = client.registerAndLogin("cb");

        try (LocalWebhookReceiver receiver = new LocalWebhookReceiver(503)) {
            ResponseEntity<String> subscription = client.postJson("/api/v1/webhooks/subscriptions", auth.token(), null,
                    "{\"url\":\"" + receiver.url() + "\",\"events\":[\"charge.paid\"]}");
            assertThat(subscription.getStatusCode()).isEqualTo(HttpStatus.CREATED);

            ResponseEntity<String> charge = client.postJson("/api/v1/charges", auth.token(),
                    "cb-charge-" + System.nanoTime(), "{\"amountCents\":4200}");
            String txid = client.json(charge).get("txid").asText();
            assertThat(client.postJson("/api/v1/demo/psp/" + txid + "/pay", auth.token(), null, "").getStatusCode())
                    .isEqualTo(HttpStatus.ACCEPTED);

            Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                JsonNode deliveries = client.json(client.get("/api/v1/webhooks/deliveries?size=10", auth.token()));
                assertThat(deliveries.get("content")).isNotEmpty();
                JsonNode delivery = deliveries.get("content").get(0);
                assertThat(delivery.get("status").asText()).isEqualTo("DEAD_LETTER");
                assertThat(delivery.get("attempts").asInt()).isEqualTo(5);
                assertThat(delivery.get("lastError").asText()).contains("Circuit breaker OPEN");
            });

            // After the breaker opened (2 failed calls), the remaining 3 attempts failed fast without HTTP calls
            assertThat(receiver.received()).hasSize(2);
        }
    }
}
