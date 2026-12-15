package com.crubellati.pixgateway;

import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.domain.IdempotencyRecord;
import com.crubellati.pixgateway.domain.OutboxEvent;
import com.crubellati.pixgateway.domain.WebhookSubscription;
import com.crubellati.pixgateway.repository.IdempotencyRecordRepository;
import com.crubellati.pixgateway.repository.OutboxEventRepository;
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
    void retentionCleanupRemovesExpiredKeysAndOldProcessedOutboxEvents() {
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

        RetentionScheduler.CleanupResult result = retentionScheduler.runCleanup();

        assertThat(result.expiredIdempotencyKeys()).isGreaterThanOrEqualTo(1);
        assertThat(result.processedOutboxEvents()).isGreaterThanOrEqualTo(1);
        assertThat(idempotencyRecordRepository.findByMerchantIdAndIdempotencyKey(merchantId, "expired-key-" + merchantId)).isEmpty();
        assertThat(idempotencyRecordRepository.findByMerchantIdAndIdempotencyKey(merchantId, "active-key-" + merchantId)).isPresent();
        assertThat(outboxEventRepository.findById(oldProcessed.getId())).isEmpty();
        assertThat(outboxEventRepository.findById(recentProcessed.getId())).isPresent();
        assertThat(outboxEventRepository.findById(pendingOld.getId())).isPresent();
        outboxEventRepository.deleteById(pendingOld.getId());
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
}
