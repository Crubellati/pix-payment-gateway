package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.config.AppProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

@Component
public class JdkWebhookHttpClient implements WebhookHttpClient {

    private final HttpClient httpClient;
    private final Duration requestTimeout;

    public JdkWebhookHttpClient(AppProperties properties) {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.getWebhooks().getConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.requestTimeout = properties.getWebhooks().getRequestTimeout();
    }

    @Override
    public WebhookHttpResult post(String url, Map<String, String> headers, String body) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(requestTimeout)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            headers.forEach(builder::header);
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return new WebhookHttpResult(response.statusCode(), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new WebhookHttpResult(0, "Interrupted while calling webhook subscriber");
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getClass().getSimpleName() + ": " + e.getMessage();
            return new WebhookHttpResult(0, message);
        }
    }
}
