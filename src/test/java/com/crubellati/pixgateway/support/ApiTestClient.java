package com.crubellati.pixgateway.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

/** Tiny HTTP client for tests built on the JDK HttpClient (no retry/streaming quirks on 401). */
public class ApiTestClient {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ObjectMapper objectMapper;
    private final String baseUrl;

    public ApiTestClient(ObjectMapper objectMapper, int port) {
        this.objectMapper = objectMapper;
        this.baseUrl = "http://localhost:" + port;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public ResponseEntity<String> postJson(String path, String token, String idempotencyKey, String jsonBody) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json");
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody, StandardCharsets.UTF_8));
        return send(builder.build());
    }

    public ResponseEntity<String> get(String path, String token) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder.build());
    }

    public ResponseEntity<String> delete(String path, String token) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .DELETE();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder.build());
    }

    public ResponseEntity<String> getWithHeader(String path, String token, String headerName, String headerValue) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (headerName != null && headerValue != null) {
            builder.header(headerName, headerValue);
        }
        return send(builder.build());
    }

    public ResponseEntity<String> getWithApiKey(String path, String apiKey) {
        return getWithHeader(path, null, "X-API-Key", apiKey);
    }

    public ResponseEntity<String> postJsonWithApiKey(String path, String apiKey, String idempotencyKey, String jsonBody) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-API-Key", apiKey);
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody, StandardCharsets.UTF_8));
        return send(builder.build());
    }

    public ResponseEntity<byte[]> getBinary(String path, String token) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        try {
            HttpResponse<byte[]> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            HttpHeaders headers = new HttpHeaders();
            response.headers().map().forEach((name, values) -> headers.addAll(name, values));
            return ResponseEntity.status(response.statusCode()).headers(headers).body(response.body());
        } catch (Exception e) {
            throw new IllegalStateException("HTTP call failed: GET " + path, e);
        }
    }

    public ResponseEntity<String> postRawPspWebhook(String path, String rawBody, String signature, String timestamp) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json");
        if (signature != null) {
            builder.header("X-PSP-Signature", signature);
        }
        if (timestamp != null) {
            builder.header("X-PSP-Timestamp", timestamp);
        }
        builder.POST(HttpRequest.BodyPublishers.ofString(rawBody, StandardCharsets.UTF_8));
        return send(builder.build());
    }

    private ResponseEntity<String> send(HttpRequest request) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            HttpHeaders headers = new HttpHeaders();
            response.headers().map().forEach((name, values) -> headers.addAll(name, values));
            return ResponseEntity.status(response.statusCode()).headers(headers).body(response.body());
        } catch (Exception e) {
            throw new IllegalStateException("HTTP call failed: " + request.method() + " " + request.uri(), e);
        }
    }

    public JsonNode json(ResponseEntity<String> response) {
        return json(response.getBody());
    }

    public JsonNode json(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            throw new IllegalStateException("Not valid JSON: " + body, e);
        }
    }

    public String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public AuthSession registerAndLogin(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@test.dev";
        String registerBody = "{\"name\":\"Test Merchant\",\"email\":\"" + email
                + "\",\"password\":\"password123\",\"pixKey\":\"" + email + "\"}";
        ResponseEntity<String> registered = postJson("/api/v1/auth/register", null, null, registerBody);
        if (!registered.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("Register failed: " + registered.getStatusCode() + " " + registered.getBody());
        }
        ResponseEntity<String> login = postJson("/api/v1/auth/login", null, null,
                "{\"email\":\"" + email + "\",\"password\":\"password123\"}");
        if (!login.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("Login failed: " + login.getStatusCode() + " " + login.getBody());
        }
        JsonNode node = json(login);
        return new AuthSession(node.get("accessToken").asText(),
                UUID.fromString(node.get("merchant").get("id").asText()), email);
    }

    public record AuthSession(String token, UUID merchantId, String email) {
    }
}
