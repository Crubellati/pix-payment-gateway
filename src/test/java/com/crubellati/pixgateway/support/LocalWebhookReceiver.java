package com.crubellati.pixgateway.support;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Real HTTP server used by tests as a merchant webhook endpoint. */
public class LocalWebhookReceiver implements AutoCloseable {

    private final HttpServer server;
    private final List<ReceivedWebhook> received = new CopyOnWriteArrayList<>();
    private final AtomicInteger responseStatus;

    public LocalWebhookReceiver(int responseStatus) throws IOException {
        this.responseStatus = new AtomicInteger(responseStatus);
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        this.server.createContext("/hook", exchange -> {
            byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
            Map<String, String> headers = new HashMap<>();
            exchange.getRequestHeaders().forEach((key, values) ->
                    headers.put(key.toLowerCase(Locale.ROOT), values.isEmpty() ? "" : values.getFirst()));
            received.add(new ReceivedWebhook(headers, new String(bodyBytes, StandardCharsets.UTF_8)));
            byte[] response = "{\"received\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(this.responseStatus.get(), response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        this.server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    }

    public void setResponseStatus(int status) {
        responseStatus.set(status);
    }

    public List<ReceivedWebhook> received() {
        return List.copyOf(received);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public record ReceivedWebhook(Map<String, String> headers, String body) {
    }
}
