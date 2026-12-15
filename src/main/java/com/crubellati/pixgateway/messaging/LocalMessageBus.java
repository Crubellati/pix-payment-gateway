package com.crubellati.pixgateway.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * In-process message bus for the local/demo profile. Same queue semantics as RabbitMQ
 * (asynchronous, one executor per message) using Java 21 virtual threads.
 */
public class LocalMessageBus implements MessageBus {

    private static final Logger log = LoggerFactory.getLogger(LocalMessageBus.class);

    private final Map<String, List<Consumer<String>>> handlers = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public void register(String queue, Consumer<String> handler) {
        handlers.computeIfAbsent(queue, k -> new CopyOnWriteArrayList<>()).add(handler);
    }

    @Override
    public void publish(String queue, String payload) {
        List<Consumer<String>> queueHandlers = handlers.getOrDefault(queue, List.of());
        if (queueHandlers.isEmpty()) {
            log.warn("No local handler registered for queue {}", queue);
            return;
        }
        log.debug("Publishing message to local queue {}: {}", queue, payload);
        for (Consumer<String> handler : queueHandlers) {
            executor.submit(() -> {
                try {
                    log.debug("Consuming message from local queue {}", queue);
                    handler.accept(payload);
                } catch (Exception e) {
                    log.error("Unhandled error processing message from queue {}", queue, e);
                }
            });
        }
    }

    public void shutdown() {
        executor.shutdown();
    }
}
