package com.crubellati.pixgateway.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory SSE fan-out per merchant (used by the admin dashboard).
 */
@Component
public class ChargeEventBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(ChargeEventBroadcaster.class);
    private static final long EMITTER_TIMEOUT_MILLIS = 30 * 60 * 1000L;

    private final Map<UUID, List<SseEmitter>> emitters = new ConcurrentHashMap<>();

    public SseEmitter subscribe(UUID merchantId) {
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MILLIS);
        emitters.computeIfAbsent(merchantId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        Runnable remove = () -> remove(merchantId, emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(error -> remove.run());
        try {
            emitter.send(SseEmitter.event().name("connected").data("{\"status\":\"connected\"}"));
        } catch (IOException e) {
            remove.run();
        }
        return emitter;
    }

    public void broadcast(UUID merchantId, String eventType, String payloadJson) {
        List<SseEmitter> merchantEmitters = emitters.get(merchantId);
        if (merchantEmitters == null || merchantEmitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : merchantEmitters) {
            try {
                emitter.send(SseEmitter.event().name("charge.updated").data(payloadJson));
            } catch (Exception e) {
                log.debug("Removing closed SSE emitter for merchant {}", merchantId);
                remove(merchantId, emitter);
            }
        }
    }

    private void remove(UUID merchantId, SseEmitter emitter) {
        List<SseEmitter> list = emitters.get(merchantId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(merchantId);
            }
        }
    }
}
