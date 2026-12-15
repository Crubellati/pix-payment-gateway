package com.crubellati.pixgateway;

import com.crubellati.pixgateway.support.ApiTestClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.capacity=3",
        "app.rate-limit.auth-capacity=100",
        "app.rate-limit.window=60s"
})
@ActiveProfiles("test")
class RateLimitIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void authenticatedRequestsAreRateLimitedPerMerchant() {
        ApiTestClient client = new ApiTestClient(objectMapper, port);
        ApiTestClient.AuthSession auth = client.registerAndLogin("ratelimit");

        for (int i = 0; i < 3; i++) {
            ResponseEntity<String> response = client.get("/api/v1/wallet", auth.token());
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("3");
            assertThat(response.getHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo(String.valueOf(2 - i));
        }

        ResponseEntity<String> blocked = client.get("/api/v1/wallet", auth.token());
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(blocked.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(client.json(blocked).get("code").asText()).isEqualTo("RATE_LIMIT_EXCEEDED");

        // Another merchant has its own bucket
        ApiTestClient.AuthSession other = client.registerAndLogin("ratelimit-other");
        assertThat(client.get("/api/v1/wallet", other.token()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
