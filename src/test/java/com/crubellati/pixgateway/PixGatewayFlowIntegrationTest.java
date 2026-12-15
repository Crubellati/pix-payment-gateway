package com.crubellati.pixgateway;

import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.service.PixPayloadBuilder;
import com.crubellati.pixgateway.service.PspWebhookPayload;
import com.crubellati.pixgateway.support.ApiTestClient;
import com.crubellati.pixgateway.support.LocalWebhookReceiver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class PixGatewayFlowIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${app.psp.webhook-secret}")
    private String pspSecret;

    private ApiTestClient client;

    @BeforeEach
    void setUp() {
        client = new ApiTestClient(objectMapper, port);
    }

    // ------------------------------------------------------------------ helpers

    private ResponseEntity<String> sendPspWebhook(String rawBody, String secret, long timestampEpochSeconds) {
        String signature = "sha256=" + HmacUtils.hmacSha256Hex(secret, timestampEpochSeconds + "." + rawBody);
        return client.postRawPspWebhook("/api/v1/psp/webhooks", rawBody, signature, String.valueOf(timestampEpochSeconds));
    }

    private ResponseEntity<String> sendPspPaymentConfirmed(String eventId, String txid, long amountCents) {
        String raw = client.toJson(new PspWebhookPayload(eventId, "pix.payment.confirmed", txid,
                "E" + UUID.randomUUID().toString().replace("-", "").toUpperCase(), amountCents, Instant.now()));
        return sendPspWebhook(raw, pspSecret, Instant.now().getEpochSecond());
    }

    private String createCharge(ApiTestClient.AuthSession auth, long amountCents, String description) {
        String body = "{\"amountCents\":" + amountCents + ",\"description\":\"" + description + "\"}";
        ResponseEntity<String> response = client.postJson("/api/v1/charges", auth.token(),
                "charge-" + UUID.randomUUID(), body);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return client.json(response).get("txid").asText();
    }

    private String subscribe(ApiTestClient.AuthSession auth, String url) {
        ResponseEntity<String> response = client.postJson("/api/v1/webhooks/subscriptions", auth.token(), null,
                "{\"url\":\"" + url + "\",\"events\":[\"charge.paid\",\"charge.refunded\"]}");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode json = client.json(response);
        assertThat(json.get("secret").asText()).startsWith("whsec_");
        return json.get("secret").asText();
    }

    private JsonNode getCharge(ApiTestClient.AuthSession auth, String txid) {
        ResponseEntity<String> response = client.get("/api/v1/charges/" + txid, auth.token());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return client.json(response);
    }

    private long walletBalance(ApiTestClient.AuthSession auth) {
        ResponseEntity<String> response = client.get("/api/v1/wallet", auth.token());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return client.json(response).get("balanceCents").asLong();
    }

    // ------------------------------------------------------------------ tests

    @Test
    void createChargeIsIdempotentAndRejectsKeyReuse() {
        ApiTestClient.AuthSession auth = client.registerAndLogin("idem");
        String idempotencyKey = "charge-key-" + UUID.randomUUID();
        String body = "{\"amountCents\":15000,\"description\":\"Notebook\"}";

        ResponseEntity<String> first = client.postJson("/api/v1/charges", auth.token(), idempotencyKey, body);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(first.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
        JsonNode charge = client.json(first);
        String txid = charge.get("txid").asText();
        assertThat(charge.get("status").asText()).isEqualTo("PENDING");
        assertThat(charge.get("amountCents").asLong()).isEqualTo(15000L);

        String pixPayload = charge.get("pixCopiaECola").asText();
        assertThat(pixPayload).startsWith("000201").contains("br.gov.bcb.pix").contains("5406150.00");
        String expectedCrc = PixPayloadBuilder.crc16Hex(pixPayload.substring(0, pixPayload.length() - 4));
        assertThat(pixPayload).endsWith("6304" + expectedCrc);

        // Retry with the same key + same payload -> identical response, no new charge
        ResponseEntity<String> replay = client.postJson("/api/v1/charges", auth.token(), idempotencyKey, body);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(client.json(replay).get("txid").asText()).isEqualTo(txid);

        ResponseEntity<String> list = client.get("/api/v1/charges?size=50", auth.token());
        assertThat(client.json(list).get("totalElements").asLong()).isEqualTo(1L);

        // Same key with a different payload -> 422
        ResponseEntity<String> reused = client.postJson("/api/v1/charges", auth.token(), idempotencyKey,
                "{\"amountCents\":99999,\"description\":\"Notebook\"}");
        assertThat(reused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(client.json(reused).get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        // Missing / invalid key
        ResponseEntity<String> missingKey = client.postJson("/api/v1/charges", auth.token(), null, body);
        assertThat(missingKey.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(client.json(missingKey).get("code").asText()).isEqualTo("MISSING_IDEMPOTENCY_KEY");

        ResponseEntity<String> shortKey = client.postJson("/api/v1/charges", auth.token(), "abc", body);
        assertThat(shortKey.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(client.json(shortKey).get("code").asText()).isEqualTo("INVALID_IDEMPOTENCY_KEY");

        // Without JWT -> 401
        ResponseEntity<String> unauthorized = client.get("/api/v1/charges/" + txid, null);
        assertThat(unauthorized.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void pspWebhookSettlementNotifiesSignedWebhookAndSupportsRefund() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("flow");
        try (LocalWebhookReceiver receiver = new LocalWebhookReceiver(200)) {
            String secret = subscribe(auth, receiver.url());
            String txid = createCharge(auth, 12345L, "Smartphone");
            String eventId = UUID.randomUUID().toString();

            // 1. PSP posts a signed webhook -> 202 Accepted (fast ack, processed asynchronously)
            ResponseEntity<String> pspResponse = sendPspPaymentConfirmed(eventId, txid, 12345L);
            assertThat(pspResponse.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(client.json(pspResponse).get("eventId").asText()).isEqualTo(eventId);

            // 2. Charge becomes PAID, wallet is credited, ledger gets a CHARGE_CREDIT entry
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(getCharge(auth, txid).get("status").asText()).isEqualTo("PAID"));
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(walletBalance(auth)).isEqualTo(12345L));
            JsonNode ledger = client.json(client.get("/api/v1/wallet/ledger?size=50", auth.token()));
            assertThat(ledger.get("content").findValuesAsText("type")).contains("CHARGE_CREDIT");

            // 3. Merchant receives exactly one signed charge.paid webhook
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(receiver.received()).hasSize(1));
            LocalWebhookReceiver.ReceivedWebhook delivered = receiver.received().getFirst();
            String timestamp = delivered.headers().get("x-pix-timestamp");
            assertThat(delivered.headers().get("x-pix-event")).isEqualTo("charge.paid");
            assertThat(delivered.headers().get("x-pix-signature"))
                    .isEqualTo("sha256=" + HmacUtils.hmacSha256Hex(secret, timestamp + "." + delivered.body()));
            JsonNode payload = client.json(delivered.body());
            assertThat(payload.get("type").asText()).isEqualTo("charge.paid");
            assertThat(payload.get("data").get("txid").asText()).isEqualTo(txid);
            assertThat(payload.get("data").get("status").asText()).isEqualTo("PAID");

            ResponseEntity<String> deliveries = client.get("/api/v1/webhooks/deliveries?status=DELIVERED", auth.token());
            JsonNode deliveriesJson = client.json(deliveries);
            assertThat(deliveriesJson.get("content")).hasSize(1);
            assertThat(deliveriesJson.get("content").get(0).get("attempts").asInt()).isEqualTo(1);

            // 4. Duplicated PSP event (same eventId) and a second event for the same txid are both ignored
            String raw = client.toJson(new PspWebhookPayload(eventId, "pix.payment.confirmed", txid,
                    "E" + UUID.randomUUID().toString().replace("-", "").toUpperCase(), 12345L, Instant.now()));
            assertThat(sendPspWebhook(raw, pspSecret, Instant.now().getEpochSecond()).getStatusCode())
                    .isEqualTo(HttpStatus.ACCEPTED);
            assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid, 12345L).getStatusCode())
                    .isEqualTo(HttpStatus.ACCEPTED);
            Thread.sleep(700);
            assertThat(walletBalance(auth)).isEqualTo(12345L);
            assertThat(receiver.received()).hasSize(1);
            JsonNode ledgerAfterDuplicates = client.json(client.get("/api/v1/wallet/ledger?size=50", auth.token()));
            long credits = 0;
            for (JsonNode entry : ledgerAfterDuplicates.get("content")) {
                if ("CHARGE_CREDIT".equals(entry.get("type").asText())) {
                    credits++;
                }
            }
            assertThat(credits).isEqualTo(1);

            // 5. Event with wrong amount is accepted but does not settle a new charge
            String txid2 = createCharge(auth, 5000L, "Wrong amount");
            assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid2, 1L).getStatusCode())
                    .isEqualTo(HttpStatus.ACCEPTED);
            Thread.sleep(700);
            assertThat(getCharge(auth, txid2).get("status").asText()).isEqualTo("PENDING");
            assertThat(walletBalance(auth)).isEqualTo(12345L);

            // 6. Refund is idempotent, debits the wallet and emits a charge.refunded webhook
            String refundKey = "refund-" + UUID.randomUUID();
            ResponseEntity<String> refund = client.postJson("/api/v1/charges/" + txid + "/refund", auth.token(), refundKey, "");
            assertThat(refund.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(refund.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
            assertThat(client.json(refund).get("status").asText()).isEqualTo("REFUNDED");

            ResponseEntity<String> refundReplay = client.postJson("/api/v1/charges/" + txid + "/refund", auth.token(), refundKey, "");
            assertThat(refundReplay.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(refundReplay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");

            ResponseEntity<String> secondRefund = client.postJson("/api/v1/charges/" + txid + "/refund", auth.token(),
                    "refund-" + UUID.randomUUID(), "");
            assertThat(secondRefund.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(client.json(secondRefund).get("code").asText()).isEqualTo("CHARGE_ALREADY_REFUNDED");

            assertThat(walletBalance(auth)).isZero();
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(receiver.received()).hasSize(2));
            LocalWebhookReceiver.ReceivedWebhook refundWebhook = receiver.received().get(1);
            assertThat(refundWebhook.headers().get("x-pix-event")).isEqualTo("charge.refunded");
            assertThat(HmacUtils.verifySha256Header(secret,
                    refundWebhook.headers().get("x-pix-timestamp") + "." + refundWebhook.body(),
                    refundWebhook.headers().get("x-pix-signature"))).isTrue();
            assertThat(client.json(refundWebhook.body()).get("data").get("status").asText()).isEqualTo("REFUNDED");
        }
    }

    @Test
    void invalidPspWebhookRequestsAreRejected() {
        String raw = client.toJson(new PspWebhookPayload(UUID.randomUUID().toString(), "pix.payment.confirmed",
                "TX123", "E123", 1000L, Instant.now()));
        long now = Instant.now().getEpochSecond();

        ResponseEntity<String> wrongSignature = sendPspWebhook(raw, "wrong-secret", now);
        assertThat(wrongSignature.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(client.json(wrongSignature).get("code").asText()).isEqualTo("INVALID_SIGNATURE");

        ResponseEntity<String> stale = sendPspWebhook(raw, pspSecret, now - 3600);
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(client.json(stale).get("code").asText()).isEqualTo("STALE_WEBHOOK");

        ResponseEntity<String> missingHeaders = client.postRawPspWebhook("/api/v1/psp/webhooks", raw, null, null);
        assertThat(missingHeaders.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<String> malformed = sendPspWebhook("{not-json", pspSecret, now);
        assertThat(malformed.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(client.json(malformed).get("code").asText()).isEqualTo("INVALID_PSP_WEBHOOK");
    }

    @Test
    void concurrentPayoutsNeverProduceNegativeBalance() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("payout");
        String txid = createCharge(auth, 10000L, "Payout funding");
        assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid, 10000L).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(walletBalance(auth)).isEqualTo(10000L));

        int threads = 4;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                String key = "payout-" + i + "-" + UUID.randomUUID();
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    ResponseEntity<String> response = client.postJson("/api/v1/wallet/payouts", auth.token(), key,
                            "{\"amountCents\":10000}");
                    statuses.add(response.getStatusCode().value());
                    bodies.add(response.getBody());
                }));
            }
            ready.await();
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }

        long created = statuses.stream().filter(status -> status == 201).count();
        long unprocessable = statuses.stream().filter(status -> status == 422).count();
        assertThat(created).as("only one payout must win; statuses=%s bodies=%s", statuses, bodies).isEqualTo(1);
        assertThat(unprocessable).as("the others must fail with insufficient funds; statuses=%s", statuses).isEqualTo(3);
        for (String body : bodies) {
            JsonNode node = client.json(body);
            if (node.has("code")) {
                assertThat(node.get("code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
            }
        }

        assertThat(walletBalance(auth)).isZero();
        JsonNode ledger = client.json(client.get("/api/v1/wallet/ledger?size=50", auth.token()));
        long payouts = 0;
        for (JsonNode entry : ledger.get("content")) {
            if ("PAYOUT_DEBIT".equals(entry.get("type").asText())) {
                payouts++;
            }
        }
        assertThat(payouts).isEqualTo(1);
    }

    @Test
    void failingWebhookRetriesAndDeadLettersThenReplayDelivers() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("dlq");
        try (LocalWebhookReceiver receiver = new LocalWebhookReceiver(500)) {
            subscribe(auth, receiver.url());
            String txid = createCharge(auth, 7000L, "Dead letter test");

            // Demo helper sends a properly signed PSP webhook to the public receiver endpoint
            ResponseEntity<String> simulated = client.postJson("/api/v1/demo/psp/" + txid + "/pay", auth.token(), null, "");
            assertThat(simulated.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

            Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                JsonNode deliveries = client.json(client.get("/api/v1/webhooks/deliveries?size=10", auth.token()));
                assertThat(deliveries.get("content")).isNotEmpty();
                JsonNode delivery = deliveries.get("content").get(0);
                assertThat(delivery.get("status").asText()).isEqualTo("DEAD_LETTER");
                assertThat(delivery.get("attempts").asInt()).isEqualTo(3);
                assertThat(delivery.get("lastStatusCode").asInt()).isEqualTo(500);
            });
            assertThat(receiver.received()).hasSize(3);
            assertThat(walletBalance(auth)).isEqualTo(7000L);

            JsonNode deadLetter = client.json(client.get("/api/v1/webhooks/deliveries?status=DEAD_LETTER", auth.token()));
            String deliveryId = deadLetter.get("content").get(0).get("id").asText();

            // Subscriber recovers -> admin/merchant replays the dead-lettered delivery
            receiver.setResponseStatus(200);
            ResponseEntity<String> replay = client.postJson("/api/v1/webhooks/deliveries/" + deliveryId + "/replay",
                    auth.token(), null, "");
            assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(client.json(replay).get("status").asText()).isEqualTo("PENDING");

            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                JsonNode deliveries = client.json(client.get("/api/v1/webhooks/deliveries?size=10", auth.token()));
                assertThat(deliveries.get("content").get(0).get("status").asText()).isEqualTo("DELIVERED");
                assertThat(deliveries.get("content").get(0).get("attempts").asInt()).isEqualTo(1);
            });
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(receiver.received()).hasSize(4));
            LocalWebhookReceiver.ReceivedWebhook replayWebhook = receiver.received().get(3);
            assertThat(replayWebhook.headers().get("x-pix-event")).isEqualTo("charge.paid");

            ResponseEntity<String> replayAgain = client.postJson("/api/v1/webhooks/deliveries/" + deliveryId + "/replay",
                    auth.token(), null, "");
            assertThat(replayAgain.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(client.json(replayAgain).get("code").asText()).isEqualTo("DELIVERY_ALREADY_DELIVERED");
        }
    }
}
