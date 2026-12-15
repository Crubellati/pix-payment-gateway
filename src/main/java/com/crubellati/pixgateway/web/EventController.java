package com.crubellati.pixgateway.web;

import com.crubellati.pixgateway.security.AuthPrincipal;
import com.crubellati.pixgateway.service.ChargeEventBroadcaster;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1/events")
@Tag(name = "Events", description = "Server-Sent Events com mudanças de status das cobranças")
public class EventController {

    private final ChargeEventBroadcaster broadcaster;

    public EventController(ChargeEventBroadcaster broadcaster) {
        this.broadcaster = broadcaster;
    }

    @GetMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Stream SSE (evento 'charge.updated'). Também aceita o JWT via ?access_token= para EventSource")
    public SseEmitter events(@AuthenticationPrincipal AuthPrincipal principal) {
        return broadcaster.subscribe(principal.merchantId());
    }
}
