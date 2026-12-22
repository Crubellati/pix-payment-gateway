package com.crubellati.pixgateway;

import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.domain.IdempotencyRecord;
import com.crubellati.pixgateway.domain.OutboxEvent;
import com.crubellati.pixgateway.domain.PspWebhookEvent;
import com.crubellati.pixgateway.domain.WebhookSubscription;
import com.crubellati.pixgateway.repository.IdempotencyRecordRepository;
import com.crubellati.pixgateway.repository.OutboxEventRepository;
import com.crubellati.pixgateway.repository.PspWebhookEventRepository;
import com.crubellati.pixgateway.repository.WebhookSubscriptionRepository;
import com.crubellati.pixgateway.security.SecretCipher;
import com.crubellati.pixgateway.service.ChargeService;
import com.crubellati.pixgateway.service.PixPayloadBuilder;
import com.crubellati.pixgateway.service.PspWebhookPayload;
import com.crubellati.pixgateway.service.RetentionScheduler;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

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

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ChargeService chargeService;

    @Autowired
    private IdempotencyRecordRepository idempotencyRecordRepository;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private PspWebhookEventRepository pspWebhookEventRepository;

    @Autowired
    private WebhookSubscriptionRepository webhookSubscriptionRepository;

    @Autowired
    private RetentionScheduler retentionScheduler;

    @Autowired
    private SecretCipher secretCipher;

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
        return subscribe(auth, url, "\"charge.paid\",\"charge.refunded\"");
    }

    private String subscribe(ApiTestClient.AuthSession auth, String url, String eventsJsonArray) {
        ResponseEntity<String> response = client.postJson("/api/v1/webhooks/subscriptions", auth.token(), null,
                "{\"url\":\"" + url + "\",\"events\":[" + eventsJsonArray + "]}");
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

        // Crafted timestamp that overflows a naive Math.abs(now - timestamp) freshness check must still be rejected
        long overflowTimestamp = Long.MIN_VALUE + Instant.now().getEpochSecond();
        ResponseEntity<String> overflow = sendPspWebhook(raw, pspSecret, overflowTimestamp);
        assertThat(overflow.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(client.json(overflow).get("code").asText()).isEqualTo("STALE_WEBHOOK");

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

    @Test
    void concurrentRequestsWithSameIdempotencyKeyCreateOnlyOneCharge() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("idem-race");
        String key = "race-key-" + UUID.randomUUID();
        String body = "{\"amountCents\":4321,\"description\":\"Race\"}";
        int threads = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<ResponseEntity<String>> responses = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    responses.add(client.postJson("/api/v1/charges", auth.token(), key, body));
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

        assertThat(responses).hasSize(2);
        for (ResponseEntity<String> response : responses) {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        Set<String> txids = responses.stream()
                .map(response -> client.json(response).get("txid").asText())
                .collect(Collectors.toSet());
        assertThat(txids).hasSize(1);
        long replayed = responses.stream()
                .filter(response -> "true".equals(response.getHeaders().getFirst("Idempotent-Replayed")))
                .count();
        assertThat(replayed).isEqualTo(1);

        JsonNode list = client.json(client.get("/api/v1/charges?size=50", auth.token()));
        assertThat(list.get("totalElements").asLong()).isEqualTo(1L);
    }

    @Test
    void merchantsCannotSeeOrRefundChargesFromOtherMerchants() {
        ApiTestClient.AuthSession alice = client.registerAndLogin("alice");
        ApiTestClient.AuthSession bob = client.registerAndLogin("bob");
        String txid = createCharge(alice, 2500L, "Alice's charge");
        assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid, 2500L).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(getCharge(alice, txid).get("status").asText()).isEqualTo("PAID"));

        ResponseEntity<String> crossGet = client.get("/api/v1/charges/" + txid, bob.token());
        assertThat(crossGet.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(client.json(crossGet).get("code").asText()).isEqualTo("CHARGE_NOT_FOUND");

        ResponseEntity<String> crossRefund = client.postJson("/api/v1/charges/" + txid + "/refund",
                bob.token(), "bob-refund-" + UUID.randomUUID(), "");
        assertThat(crossRefund.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(getCharge(alice, txid).get("status").asText()).isEqualTo("PAID");
        assertThat(walletBalance(alice)).isEqualTo(2500L);
        assertThat(walletBalance(bob)).isZero();

        JsonNode bobCharges = client.json(client.get("/api/v1/charges?size=50", bob.token()));
        assertThat(bobCharges.get("totalElements").asLong()).isZero();
        JsonNode bobDeliveries = client.json(client.get("/api/v1/webhooks/deliveries?size=10", bob.token()));
        assertThat(bobDeliveries.get("totalElements").asLong()).isZero();
    }

    @Test
    void expiredChargesAreMarkedAndCannotBePaidOrRefunded() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("expiry");
        String txid = createCharge(auth, 3000L, "Will expire");
        jdbcTemplate.update("update charges set expires_at = ? where txid = ?",
                Timestamp.from(Instant.now().minus(Duration.ofMinutes(5))), txid);

        chargeService.expirePendingCharges();

        assertThat(getCharge(auth, txid).get("status").asText()).isEqualTo("EXPIRED");

        ResponseEntity<String> pay = client.postJson("/api/v1/demo/psp/" + txid + "/pay", auth.token(), null, "");
        assertThat(pay.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(client.json(pay).get("code").asText()).isEqualTo("CHARGE_NOT_PAYABLE");

        ResponseEntity<String> refund = client.postJson("/api/v1/charges/" + txid + "/refund",
                auth.token(), "refund-exp-" + UUID.randomUUID(), "");
        assertThat(refund.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(client.json(refund).get("code").asText()).isEqualTo("CHARGE_NOT_REFUNDABLE");

        // A late PSP confirmation is acknowledged but does not resurrect an EXPIRED charge
        assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid, 3000L).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        Thread.sleep(700);
        assertThat(getCharge(auth, txid).get("status").asText()).isEqualTo("EXPIRED");
        assertThat(walletBalance(auth)).isZero();
    }

    @Test
    void walletReconciliationMatchesLedgerAfterPaymentsRefundAndPayout() {
        ApiTestClient.AuthSession auth = client.registerAndLogin("recon");
        JsonNode initial = client.json(client.get("/api/v1/wallet/reconciliation", auth.token()));
        assertThat(initial.get("consistent").asBoolean()).isTrue();
        assertThat(initial.get("ledgerEntries").asInt()).isZero();

        String txid1 = createCharge(auth, 5000L, "Charge 1");
        String txid2 = createCharge(auth, 3000L, "Charge 2");
        assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid1, 5000L).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid2, 3000L).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(walletBalance(auth)).isEqualTo(8000L));

        assertThat(client.postJson("/api/v1/charges/" + txid1 + "/refund", auth.token(),
                "refund-recon-" + UUID.randomUUID(), "").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(client.postJson("/api/v1/wallet/payouts", auth.token(),
                "payout-recon-" + UUID.randomUUID(), "{\"amountCents\":1000}").getStatusCode())
                .isEqualTo(HttpStatus.CREATED);

        JsonNode reconciliation = client.json(client.get("/api/v1/wallet/reconciliation", auth.token()));
        assertThat(reconciliation.get("consistent").asBoolean()).isTrue();
        assertThat(reconciliation.get("walletBalanceCents").asLong()).isEqualTo(2000L);
        assertThat(reconciliation.get("ledgerBalanceCents").asLong()).isEqualTo(2000L);
        assertThat(reconciliation.get("ledgerEntries").asInt()).isEqualTo(4); // 2 credits + 1 refund debit + 1 payout debit
    }

    @Test
    void refundFailsWithInsufficientFundsWhenBalanceWasAlreadyWithdrawn() {
        ApiTestClient.AuthSession auth = client.registerAndLogin("refund-funds");
        String txid = createCharge(auth, 8000L, "Withdrawn funds");
        assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid, 8000L).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(walletBalance(auth)).isEqualTo(8000L));

        ResponseEntity<String> payout = client.postJson("/api/v1/wallet/payouts", auth.token(),
                "payout-funds-" + UUID.randomUUID(), "{\"amountCents\":5000}");
        assertThat(payout.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<String> refund = client.postJson("/api/v1/charges/" + txid + "/refund", auth.token(),
                "refund-funds-" + UUID.randomUUID(), "");
        assertThat(refund.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(client.json(refund).get("code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(getCharge(auth, txid).get("status").asText()).isEqualTo("PAID");
        assertThat(walletBalance(auth)).isEqualTo(3000L);
        assertThat(client.json(client.get("/api/v1/wallet/reconciliation", auth.token())).get("consistent").asBoolean()).isTrue();
    }

    @Test
    void webhookSecretIsEncryptedAtRestAndCanBeRotated() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("rotate");
        try (LocalWebhookReceiver receiver = new LocalWebhookReceiver(200)) {
            ResponseEntity<String> created = client.postJson("/api/v1/webhooks/subscriptions", auth.token(), null,
                    "{\"url\":\"" + receiver.url() + "\",\"events\":[\"charge.paid\"]}");
            assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            JsonNode createdJson = client.json(created);
            UUID subscriptionId = UUID.fromString(createdJson.get("id").asText());
            String firstSecret = createdJson.get("secret").asText();
            assertThat(firstSecret).startsWith("whsec_");

            WebhookSubscription stored = webhookSubscriptionRepository.findById(subscriptionId).orElseThrow();
            assertThat(stored.getSecret()).startsWith(SecretCipher.PREFIX).doesNotContain(firstSecret);
            assertThat(secretCipher.decrypt(stored.getSecret())).isEqualTo(firstSecret);

            ResponseEntity<String> listed = client.get("/api/v1/webhooks/subscriptions", auth.token());
            JsonNode listedJson = client.json(listed);
            assertThat(listedJson).hasSize(1);
            assertThat(listedJson.get(0).has("secret")).isFalse();

            ResponseEntity<String> rotated = client.postJson("/api/v1/webhooks/subscriptions/" + subscriptionId + "/rotate-secret",
                    auth.token(), null, "");
            assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
            String secondSecret = client.json(rotated).get("secret").asText();
            assertThat(secondSecret).startsWith("whsec_").isNotEqualTo(firstSecret);

            WebhookSubscription reloaded = webhookSubscriptionRepository.findById(subscriptionId).orElseThrow();
            assertThat(reloaded.getSecret()).startsWith(SecretCipher.PREFIX).doesNotContain(secondSecret);
            assertThat(secretCipher.decrypt(reloaded.getSecret())).isEqualTo(secondSecret);

            String txid = createCharge(auth, 1500L, "Rotated secret charge");
            assertThat(client.postJson("/api/v1/demo/psp/" + txid + "/pay", auth.token(), null, "").getStatusCode())
                    .isEqualTo(HttpStatus.ACCEPTED);
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(receiver.received()).hasSize(1));
            LocalWebhookReceiver.ReceivedWebhook delivered = receiver.received().getFirst();
            String signedContent = delivered.headers().get("x-pix-timestamp") + "." + delivered.body();
            assertThat(HmacUtils.verifySha256Header(secondSecret, signedContent, delivered.headers().get("x-pix-signature"))).isTrue();
            assertThat(HmacUtils.verifySha256Header(firstSecret, signedContent, delivered.headers().get("x-pix-signature"))).isFalse();
        }
    }

    @Test
    void retentionCleanupRemovesExpiredKeysAndOldProcessedOutboxAndPspEvents() {
        UUID merchantId = UUID.randomUUID();
        Instant now = Instant.now();
        idempotencyRecordRepository.save(IdempotencyRecord.create(merchantId, "expired-key-" + merchantId, "hash", 201, "{}",
                now.minus(Duration.ofDays(2)), now.minus(Duration.ofDays(1))));
        idempotencyRecordRepository.save(IdempotencyRecord.create(merchantId, "active-key-" + merchantId, "hash", 201, "{}",
                now, now.plus(Duration.ofDays(1))));

        OutboxEvent oldProcessed = OutboxEvent.create(merchantId, "tx-old", "charge.paid", "{}", now.minus(Duration.ofDays(10)));
        oldProcessed.markPublished(now.minus(Duration.ofDays(10)));
        OutboxEvent recentProcessed = OutboxEvent.create(merchantId, "tx-recent", "charge.paid", "{}", now.minus(Duration.ofHours(1)));
        recentProcessed.markPublished(now.minus(Duration.ofHours(1)));
        OutboxEvent pendingOld = OutboxEvent.create(merchantId, "tx-pending", "charge.paid", "{}", now.minus(Duration.ofDays(10)));
        outboxEventRepository.saveAll(List.of(oldProcessed, recentProcessed, pendingOld));

        String oldPspEventId = "old-psp-" + merchantId;
        String recentPspEventId = "recent-psp-" + merchantId;
        pspWebhookEventRepository.save(PspWebhookEvent.create(oldPspEventId, "pix.payment.confirmed", "tx-old", now.minus(Duration.ofDays(10))));
        pspWebhookEventRepository.save(PspWebhookEvent.create(recentPspEventId, "pix.payment.confirmed", "tx-recent", now.minus(Duration.ofHours(1))));

        RetentionScheduler.CleanupResult result = retentionScheduler.runCleanup();

        assertThat(result.expiredIdempotencyKeys()).isGreaterThanOrEqualTo(1);
        assertThat(result.processedOutboxEvents()).isGreaterThanOrEqualTo(1);
        assertThat(result.processedPspWebhookEvents()).isGreaterThanOrEqualTo(1);
        assertThat(idempotencyRecordRepository.findByMerchantIdAndIdempotencyKey(merchantId, "expired-key-" + merchantId)).isEmpty();
        assertThat(idempotencyRecordRepository.findByMerchantIdAndIdempotencyKey(merchantId, "active-key-" + merchantId)).isPresent();
        assertThat(outboxEventRepository.findById(oldProcessed.getId())).isEmpty();
        assertThat(outboxEventRepository.findById(recentProcessed.getId())).isPresent();
        assertThat(outboxEventRepository.findById(pendingOld.getId())).isPresent();
        assertThat(pspWebhookEventRepository.existsById(oldPspEventId)).isFalse();
        assertThat(pspWebhookEventRepository.existsById(recentPspEventId)).isTrue();
        outboxEventRepository.deleteById(pendingOld.getId());
        pspWebhookEventRepository.deleteById(recentPspEventId);
    }

    @Test
    void sseStreamReceivesChargeUpdatedEventAfterPayment() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("sse");
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(client.baseUrl() + "/api/v1/events?access_token=" + auth.token()))
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        CompletableFuture<HttpResponse<InputStream>> future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response = future.get(5, TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(HttpStatus.OK.value());

        List<String> lines = new CopyOnWriteArrayList<>();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (BufferedReader bufferedReader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = bufferedReader.readLine()) != null) {
                    lines.add(line);
                }
            } catch (Exception ignored) {
                // stream closed when the test finishes
            }
        });
        try {
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(lines).anyMatch(line -> line.contains("event:connected")));

            String txid = createCharge(auth, 1357L, "SSE charge");
            assertThat(client.postJson("/api/v1/demo/psp/" + txid + "/pay", auth.token(), null, "").getStatusCode())
                    .isEqualTo(HttpStatus.ACCEPTED);

            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                assertThat(lines).anyMatch(line -> line.contains("event:charge.updated"));
                assertThat(lines).anyMatch(line -> line.contains(txid) && line.contains("PAID") && line.contains("charge.paid"));
            });
        } finally {
            response.body().close();
            reader.interrupt();
        }
    }

    @Test
    void partialRefundsAreCumulativeIdempotentAndEmitSignedWebhooks() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("partial-refund");
        try (LocalWebhookReceiver receiver = new LocalWebhookReceiver(200)) {
            String secret = subscribe(auth, receiver.url());
            String txid = createCharge(auth, 10000L, "Partial refund charge");
            assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid, 10000L).getStatusCode())
                    .isEqualTo(HttpStatus.ACCEPTED);
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(walletBalance(auth)).isEqualTo(10000L));

            String firstKey = "refund-partial-1-" + UUID.randomUUID();
            ResponseEntity<String> firstRefund = client.postJson("/api/v1/charges/" + txid + "/refund",
                    auth.token(), firstKey, "{\"amountCents\":3000}");
            assertThat(firstRefund.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode firstJson = client.json(firstRefund);
            assertThat(firstJson.get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
            assertThat(firstJson.get("refundedAmountCents").asLong()).isEqualTo(3000L);
            assertThat(walletBalance(auth)).isEqualTo(7000L);

            // Replay of the same partial refund key + same amount -> no second debit
            ResponseEntity<String> replay = client.postJson("/api/v1/charges/" + txid + "/refund",
                    auth.token(), firstKey, "{\"amountCents\":3000}");
            assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
            assertThat(client.json(replay).get("refundedAmountCents").asLong()).isEqualTo(3000L);
            assertThat(walletBalance(auth)).isEqualTo(7000L);

            // Same key with a different amount -> 422
            ResponseEntity<String> reusedKey = client.postJson("/api/v1/charges/" + txid + "/refund",
                    auth.token(), firstKey, "{\"amountCents\":4000}");
            assertThat(reusedKey.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(client.json(reusedKey).get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

            // Amount above the remaining refundable -> 422 with details
            ResponseEntity<String> excessive = client.postJson("/api/v1/charges/" + txid + "/refund",
                    auth.token(), "refund-over-" + UUID.randomUUID(), "{\"amountCents\":8000}");
            assertThat(excessive.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            JsonNode excessiveJson = client.json(excessive);
            assertThat(excessiveJson.get("code").asText()).isEqualTo("REFUND_EXCEEDS_REMAINING");
            assertThat(excessiveJson.get("details").get("remainingRefundableCents").asLong()).isEqualTo(7000L);
            assertThat(excessiveJson.get("details").get("requestedAmountCents").asLong()).isEqualTo(8000L);

            // Zero amount -> bean validation 400
            ResponseEntity<String> zero = client.postJson("/api/v1/charges/" + txid + "/refund",
                    auth.token(), "refund-zero-" + UUID.randomUUID(), "{\"amountCents\":0}");
            assertThat(zero.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(client.json(zero).get("code").asText()).isEqualTo("VALIDATION_ERROR");

            // First charge.refunded webhook carries the partial refund breakdown
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(receiver.received()).hasSize(2));
            LocalWebhookReceiver.ReceivedWebhook partialWebhook = receiver.received().get(1);
            assertThat(partialWebhook.headers().get("x-pix-event")).isEqualTo("charge.refunded");
            String signedContent = partialWebhook.headers().get("x-pix-timestamp") + "." + partialWebhook.body();
            assertThat(HmacUtils.verifySha256Header(secret, signedContent, partialWebhook.headers().get("x-pix-signature"))).isTrue();
            JsonNode partialData = client.json(partialWebhook.body()).get("data");
            assertThat(partialData.get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
            assertThat(partialData.get("refundedAmountCents").asLong()).isEqualTo(3000L);
            assertThat(partialData.get("totalRefundedCents").asLong()).isEqualTo(3000L);
            assertThat(partialData.get("remainingAmountCents").asLong()).isEqualTo(7000L);

            // Refund the remaining amount -> REFUNDED
            ResponseEntity<String> finalRefund = client.postJson("/api/v1/charges/" + txid + "/refund",
                    auth.token(), "refund-partial-2-" + UUID.randomUUID(), "{\"amountCents\":7000}");
            assertThat(finalRefund.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode finalJson = client.json(finalRefund);
            assertThat(finalJson.get("status").asText()).isEqualTo("REFUNDED");
            assertThat(finalJson.get("refundedAmountCents").asLong()).isEqualTo(10000L);
            assertThat(walletBalance(auth)).isZero();

            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(receiver.received()).hasSize(3));
            JsonNode finalData = client.json(receiver.received().get(2).body()).get("data");
            assertThat(finalData.get("status").asText()).isEqualTo("REFUNDED");
            assertThat(finalData.get("remainingAmountCents").asLong()).isZero();

            // Fully refunded charge cannot be refunded again
            ResponseEntity<String> afterFull = client.postJson("/api/v1/charges/" + txid + "/refund",
                    auth.token(), "refund-after-" + UUID.randomUUID(), "");
            assertThat(afterFull.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(client.json(afterFull).get("code").asText()).isEqualTo("CHARGE_ALREADY_REFUNDED");

            JsonNode ledger = client.json(client.get("/api/v1/wallet/ledger?size=50", auth.token()));
            long refundDebits = 0;
            for (JsonNode entry : ledger.get("content")) {
                if ("REFUND_DEBIT".equals(entry.get("type").asText())) {
                    refundDebits++;
                }
            }
            assertThat(refundDebits).isEqualTo(2);
            assertThat(client.json(client.get("/api/v1/wallet/reconciliation", auth.token())).get("consistent").asBoolean()).isTrue();
        }
    }

    @Test
    void qrCodeEndpointReturnsPngWithRequestedSizeForOwnerOnly() {
        ApiTestClient.AuthSession owner = client.registerAndLogin("qr-owner");
        ApiTestClient.AuthSession other = client.registerAndLogin("qr-other");
        String txid = createCharge(owner, 5200L, "QR charge");

        ResponseEntity<byte[]> response = client.getBinary("/api/v1/charges/" + txid + "/qrcode?size=256", owner.token());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentType()).isNotNull();
        assertThat(response.getHeaders().getContentType().toString()).startsWith("image/png");
        byte[] png = response.getBody();
        assertThat(png).isNotNull();
        assertThat(png.length).isGreaterThan(500);
        assertThat(png).startsWith((byte) 0x89, (byte) 0x50, (byte) 0x4E, (byte) 0x47, (byte) 0x0D, (byte) 0x0A, (byte) 0x1A, (byte) 0x0A);
        // PNG IHDR chunk: width and height are 4-byte big-endian integers at offsets 16 and 20
        assertThat(ByteBuffer.wrap(png, 16, 4).getInt()).isEqualTo(256);
        assertThat(ByteBuffer.wrap(png, 20, 4).getInt()).isEqualTo(256);

        ResponseEntity<byte[]> invalidSize = client.getBinary("/api/v1/charges/" + txid + "/qrcode?size=10", owner.token());
        assertThat(invalidSize.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(client.json(new String(invalidSize.getBody(), StandardCharsets.UTF_8)).get("code").asText())
                .isEqualTo("INVALID_QR_SIZE");

        ResponseEntity<byte[]> fromOtherMerchant = client.getBinary("/api/v1/charges/" + txid + "/qrcode", other.token());
        assertThat(fromOtherMerchant.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<byte[]> withoutToken = client.getBinary("/api/v1/charges/" + txid + "/qrcode", null);
        assertThat(withoutToken.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void webhookStatsAndBulkDeadLetterReplayWork() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("stats");
        try (LocalWebhookReceiver receiver = new LocalWebhookReceiver(500)) {
            subscribe(auth, receiver.url());
            String txid = createCharge(auth, 2100L, "Stats charge");
            assertThat(client.postJson("/api/v1/demo/psp/" + txid + "/pay", auth.token(), null, "").getStatusCode())
                    .isEqualTo(HttpStatus.ACCEPTED);

            Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                JsonNode stats = client.json(client.get("/api/v1/webhooks/deliveries/stats", auth.token()));
                assertThat(stats.get("total").asLong()).isEqualTo(1L);
                assertThat(stats.get("deadLetter").asLong()).isEqualTo(1L);
                assertThat(stats.get("delivered").asLong()).isZero();
                assertThat(stats.get("successRate").asDouble()).isEqualTo(0.0);
            });

            receiver.setResponseStatus(200);
            ResponseEntity<String> bulkReplay = client.postJson("/api/v1/webhooks/deliveries/replay-dead-letters", auth.token(), null, "");
            assertThat(bulkReplay.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(client.json(bulkReplay).get("replayed").asInt()).isEqualTo(1);

            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                JsonNode stats = client.json(client.get("/api/v1/webhooks/deliveries/stats", auth.token()));
                assertThat(stats.get("delivered").asLong()).isEqualTo(1L);
                assertThat(stats.get("deadLetter").asLong()).isZero();
                assertThat(stats.get("failed").asLong()).isZero();
                assertThat(stats.get("pending").asLong()).isZero();
                assertThat(stats.get("successRate").asDouble()).isEqualTo(1.0);
            });
            assertThat(receiver.received()).hasSize(4); // 3 failed attempts + 1 successful replay

            ResponseEntity<String> again = client.postJson("/api/v1/webhooks/deliveries/replay-dead-letters", auth.token(), null, "");
            assertThat(again.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(client.json(again).get("replayed").asInt()).isZero();
        }
    }

    @Test
    void registerValidatesPixKeyAndRejectsDuplicateEmail() {
        String nonAsciiEmail = "nonascii-" + UUID.randomUUID().toString().substring(0, 8) + "@test.dev";
        ResponseEntity<String> invalidPixKey = client.postJson("/api/v1/auth/register", null, null,
                "{\"name\":\"Loja\",\"email\":\"" + nonAsciiEmail + "\",\"password\":\"password123\",\"pixKey\":\"chaveção@test.dev\"}");
        assertThat(invalidPixKey.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(client.json(invalidPixKey).get("code").asText()).isEqualTo("VALIDATION_ERROR");

        String email = "dup-" + UUID.randomUUID().toString().substring(0, 8) + "@test.dev";
        String body = "{\"name\":\"Loja\",\"email\":\"" + email + "\",\"password\":\"password123\",\"pixKey\":\"" + email + "\"}";
        assertThat(client.postJson("/api/v1/auth/register", null, null, body).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<String> duplicate = client.postJson("/api/v1/auth/register", null, null, body);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(client.json(duplicate).get("code").asText()).isEqualTo("EMAIL_ALREADY_REGISTERED");
    }

    @Test
    void concurrentPartialRefundsCannotExceedTheChargeAmount() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("partial-race");
        String txid = createCharge(auth, 10000L, "Partial race");
        assertThat(sendPspPaymentConfirmed(UUID.randomUUID().toString(), txid, 10000L).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(walletBalance(auth)).isEqualTo(10000L));

        int threads = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<ResponseEntity<String>> responses = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                String key = "refund-race-" + i + "-" + UUID.randomUUID();
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    responses.add(client.postJson("/api/v1/charges/" + txid + "/refund", auth.token(), key,
                            "{\"amountCents\":6000}"));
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

        assertThat(responses).hasSize(2);
        long ok = responses.stream().filter(r -> r.getStatusCode() == HttpStatus.OK).count();
        long rejected = responses.stream().filter(r -> r.getStatusCode() == HttpStatus.UNPROCESSABLE_ENTITY).count();
        assertThat(ok).as("only one 6000 partial refund can succeed on a 10000 charge").isEqualTo(1);
        assertThat(rejected).isEqualTo(1);
        for (ResponseEntity<String> response : responses) {
            if (response.getStatusCode() == HttpStatus.UNPROCESSABLE_ENTITY) {
                assertThat(client.json(response).get("code").asText()).isEqualTo("REFUND_EXCEEDS_REMAINING");
            }
        }

        JsonNode charge = getCharge(auth, txid);
        assertThat(charge.get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(charge.get("refundedAmountCents").asLong()).isEqualTo(6000L);
        assertThat(walletBalance(auth)).isEqualTo(4000L);
        JsonNode reconciliation = client.json(client.get("/api/v1/wallet/reconciliation", auth.token()));
        assertThat(reconciliation.get("consistent").asBoolean()).isTrue();
        assertThat(reconciliation.get("ledgerBalanceCents").asLong()).isEqualTo(4000L);
    }

    @Test
    void apiKeysAuthenticateMachineClientsAndCanBeRevoked() {
        ApiTestClient.AuthSession auth = client.registerAndLogin("api-key-owner");
        ApiTestClient.AuthSession other = client.registerAndLogin("api-key-other");

        ResponseEntity<String> created = client.postJson("/api/v1/api-keys", auth.token(), null, "{\"name\":\"CI pipeline\"}");
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode createdJson = client.json(created);
        String rawApiKey = createdJson.get("apiKey").asText();
        assertThat(rawApiKey).startsWith("pixk_").hasSize(53);
        assertThat(createdJson.get("keyPrefix").asText()).isEqualTo(rawApiKey.substring(0, 12));
        assertThat(createdJson.get("name").asText()).isEqualTo("CI pipeline");
        assertThat(createdJson.get("active").asBoolean()).isTrue();
        assertThat(createdJson.get("scopes")).extracting(JsonNode::asText).containsExactly("*");
        String apiKeyId = createdJson.get("id").asText();

        // Listing never exposes the raw key
        JsonNode listed = client.json(client.get("/api/v1/api-keys", auth.token()));
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).has("apiKey")).isFalse();
        assertThat(listed.get(0).get("keyPrefix").asText()).isEqualTo(rawApiKey.substring(0, 12));

        // X-API-Key authenticates as the merchant on regular API endpoints (including money-moving operations)
        ResponseEntity<String> walletViaApiKey = client.getWithApiKey("/api/v1/wallet", rawApiKey);
        assertThat(walletViaApiKey.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(client.json(walletViaApiKey).get("balanceCents").asLong()).isZero();

        ResponseEntity<String> chargeViaApiKey = client.postJsonWithApiKey("/api/v1/charges", rawApiKey,
                "api-key-charge-" + UUID.randomUUID(), "{\"amountCents\":777,\"description\":\"Created via API key\"}");
        assertThat(chargeViaApiKey.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String txid = client.json(chargeViaApiKey).get("txid").asText();
        assertThat(client.getWithApiKey("/api/v1/charges/" + txid, rawApiKey).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(client.get("/api/v1/charges/" + txid, auth.token()).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Invalid key -> 401
        assertThat(client.getWithApiKey("/api/v1/wallet", "pixk_invalid").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // Another merchant cannot revoke this key
        ResponseEntity<String> crossRevoke = client.delete("/api/v1/api-keys/" + apiKeyId, other.token());
        assertThat(crossRevoke.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(client.getWithApiKey("/api/v1/wallet", rawApiKey).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Revoke -> key stops working immediately
        ResponseEntity<String> revoked = client.delete("/api/v1/api-keys/" + apiKeyId, auth.token());
        assertThat(revoked.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(client.json(revoked).get("active").asBoolean()).isFalse();
        assertThat(client.json(revoked).has("apiKey")).isFalse();
        assertThat(client.getWithApiKey("/api/v1/wallet", rawApiKey).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void actuatorMetricsAreRestrictedToAdmins() {
        ApiTestClient.AuthSession merchant = client.registerAndLogin("metrics-merchant");

        assertThat(client.get("/actuator/metrics", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(client.get("/actuator/metrics", merchant.token()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> adminLogin = client.postJson("/api/v1/auth/login", null, null,
                "{\"email\":\"admin@pixgateway.dev\",\"password\":\"admin1234\"}");
        assertThat(adminLogin.getStatusCode()).isEqualTo(HttpStatus.OK);
        String adminToken = client.json(adminLogin).get("accessToken").asText();
        ResponseEntity<String> metrics = client.get("/actuator/metrics", adminToken);
        assertThat(metrics.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(metrics.getBody()).contains("jvm.memory.used");

        // Public health check keeps working anonymously
        ResponseEntity<String> health = client.get("/actuator/health", null);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(client.json(health).get("status").asText()).isEqualTo("UP");
    }

    @Test
    void scopedApiKeysEnforceLeastPrivilegeAndCanExpire() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("api-key-scopes");

        ResponseEntity<String> created = client.postJson("/api/v1/api-keys", auth.token(), null,
                "{\"name\":\"readonly\",\"scopes\":[\"wallet:read\",\"charges:read\"],\"expiresInDays\":30}");
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode createdJson = client.json(created);
        String rawKey = createdJson.get("apiKey").asText();
        String keyId = createdJson.get("id").asText();
        assertThat(createdJson.get("scopes")).extracting(JsonNode::asText)
                .containsExactly("charges:read", "wallet:read");
        assertThat(createdJson.get("expiresAt").isNull()).isFalse();
        assertThat(createdJson.get("lastUsedAt").isNull()).isTrue();

        // Endpoints covered by the granted scopes succeed
        assertThat(client.getWithApiKey("/api/v1/wallet", rawKey).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(client.getWithApiKey("/api/v1/wallet/ledger", rawKey).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(client.getWithApiKey("/api/v1/charges?size=5", rawKey).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> me = client.getWithApiKey("/api/v1/auth/me", rawKey);
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(client.json(me).get("email").asText()).isEqualTo(auth.email());

        // Write endpoints and resources outside the granted scopes are denied with 403 INSUFFICIENT_SCOPE
        ResponseEntity<String> deniedCharge = client.postJsonWithApiKey("/api/v1/charges", rawKey,
                "scoped-charge-" + UUID.randomUUID(), "{\"amountCents\":100,\"description\":\"denied\"}");
        assertThat(deniedCharge.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        JsonNode deniedChargeJson = client.json(deniedCharge);
        assertThat(deniedChargeJson.get("code").asText()).isEqualTo("INSUFFICIENT_SCOPE");
        assertThat(deniedChargeJson.get("details").get("requiredScope").asText()).isEqualTo("charges:write");
        assertThat(deniedChargeJson.get("details").get("grantedScopes")).extracting(JsonNode::asText)
                .containsExactly("charges:read", "wallet:read");

        ResponseEntity<String> deniedPayout = client.postJsonWithApiKey("/api/v1/wallet/payouts", rawKey,
                "scoped-payout-" + UUID.randomUUID(), "{\"amountCents\":100}");
        assertThat(deniedPayout.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(client.json(deniedPayout).get("details").get("requiredScope").asText()).isEqualTo("wallet:write");

        ResponseEntity<String> deniedKeys = client.getWithApiKey("/api/v1/api-keys", rawKey);
        assertThat(deniedKeys.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(client.json(deniedKeys).get("details").get("requiredScope").asText()).isEqualTo("api-keys:manage");

        ResponseEntity<String> deniedWebhooks = client.getWithApiKey("/api/v1/webhooks/subscriptions", rawKey);
        assertThat(deniedWebhooks.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(client.json(deniedWebhooks).get("details").get("requiredScope").asText()).isEqualTo("webhooks:read");

        // The denied request had no side effect
        assertThat(client.json(client.get("/api/v1/charges?size=5", auth.token())).get("totalElements").asLong()).isZero();

        // lastUsedAt is recorded after use and listing still hides the raw key
        JsonNode listed = client.json(client.get("/api/v1/api-keys", auth.token()));
        JsonNode listedKey = null;
        for (JsonNode node : listed) {
            if (node.get("id").asText().equals(keyId)) {
                listedKey = node;
            }
        }
        assertThat(listedKey).isNotNull();
        assertThat(listedKey.get("lastUsedAt").isNull()).isFalse();
        assertThat(listedKey.has("apiKey")).isFalse();

        // Unknown scope and out-of-range expiry are rejected at creation
        ResponseEntity<String> unknownScope = client.postJson("/api/v1/api-keys", auth.token(), null,
                "{\"name\":\"bad\",\"scopes\":[\"charges:delete\"]}");
        assertThat(unknownScope.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(client.json(unknownScope).get("code").asText()).isEqualTo("UNKNOWN_API_SCOPE");
        ResponseEntity<String> badExpiry = client.postJson("/api/v1/api-keys", auth.token(), null,
                "{\"name\":\"bad-expiry\",\"expiresInDays\":0}");
        assertThat(badExpiry.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // An expired key is rejected with 401 even though it is still marked active
        jdbcTemplate.update("update api_keys set expires_at = ? where id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofMinutes(5))), UUID.fromString(keyId));
        assertThat(client.getWithApiKey("/api/v1/wallet", rawKey).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void expiredChargeEmitsSignedChargeExpiredWebhook() throws Exception {
        ApiTestClient.AuthSession auth = client.registerAndLogin("expired-webhook");
        try (LocalWebhookReceiver receiver = new LocalWebhookReceiver(200)) {
            String secret = subscribe(auth, receiver.url(), "\"charge.paid\",\"charge.expired\"");
            String txid = createCharge(auth, 3000L, "Expiring charge");
            jdbcTemplate.update("update charges set expires_at = ? where txid = ?",
                    Timestamp.from(Instant.now().minus(Duration.ofMinutes(5))), txid);

            chargeService.expirePendingCharges();

            assertThat(getCharge(auth, txid).get("status").asText()).isEqualTo("EXPIRED");
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(receiver.received()).hasSize(1));
            LocalWebhookReceiver.ReceivedWebhook delivered = receiver.received().getFirst();
            String signedContent = delivered.headers().get("x-pix-timestamp") + "." + delivered.body();
            assertThat(delivered.headers().get("x-pix-event")).isEqualTo("charge.expired");
            assertThat(HmacUtils.verifySha256Header(secret, signedContent, delivered.headers().get("x-pix-signature"))).isTrue();
            JsonNode payload = client.json(delivered.body());
            assertThat(payload.get("type").asText()).isEqualTo("charge.expired");
            assertThat(payload.get("data").get("txid").asText()).isEqualTo(txid);
            assertThat(payload.get("data").get("amountCents").asLong()).isEqualTo(3000L);
            assertThat(payload.get("data").get("status").asText()).isEqualTo("EXPIRED");
            assertThat(payload.get("data").get("expiredAt").asText()).isNotBlank();
        }
    }

    @Test
    void requestIdHeaderIsGeneratedOrEchoedSafely() {
        ApiTestClient.AuthSession auth = client.registerAndLogin("request-id");

        ResponseEntity<String> generated = client.get("/api/v1/wallet", auth.token());
        assertThat(generated.getStatusCode()).isEqualTo(HttpStatus.OK);
        String generatedId = generated.getHeaders().getFirst("X-Request-Id");
        assertThat(generatedId).isNotBlank();
        assertThat(UUID.fromString(generatedId)).isNotNull();

        ResponseEntity<String> echoed = client.getWithHeader("/api/v1/wallet", auth.token(), "X-Request-Id", "req-12345678");
        assertThat(echoed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(echoed.getHeaders().getFirst("X-Request-Id")).isEqualTo("req-12345678");

        ResponseEntity<String> sanitized = client.getWithHeader("/api/v1/wallet", auth.token(), "X-Request-Id", "bad value!");
        assertThat(sanitized.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sanitized.getHeaders().getFirst("X-Request-Id")).isNotBlank().isNotEqualTo("bad value!");
    }
}
