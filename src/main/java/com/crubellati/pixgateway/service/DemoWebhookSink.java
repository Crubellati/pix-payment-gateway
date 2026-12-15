package com.crubellati.pixgateway.service;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

/** In-memory webhook receiver used by the demo profile to showcase deliveries and signatures. */
@Component
public class DemoWebhookSink {

    private static final int MAX_EVENTS = 50;

    private final ConcurrentLinkedDeque<Map<String, Object>> events = new ConcurrentLinkedDeque<>();
    private final AtomicLong counter = new AtomicLong();

    public int record(String event, String signature, String timestamp, String deliveryId, String rawBody) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", counter.incrementAndGet());
        entry.put("receivedAt", Instant.now().toString());
        entry.put("event", event);
        entry.put("deliveryId", deliveryId);
        entry.put("timestamp", timestamp);
        entry.put("signature", signature);
        entry.put("body", rawBody);
        events.addFirst(entry);
        while (events.size() > MAX_EVENTS) {
            events.pollLast();
        }
        return events.size();
    }

    public List<Map<String, Object>> recent() {
        return List.copyOf(events);
    }
}
