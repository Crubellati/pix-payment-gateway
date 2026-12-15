package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.config.AppProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One Resilience4j CircuitBreaker per subscriber URL: a broken subscriber fails fast
 * instead of consuming delivery workers, and recovers automatically (HALF_OPEN probe calls).
 */
@Component
public class WebhookCircuitBreakers {

    private static final Logger log = LoggerFactory.getLogger(WebhookCircuitBreakers.class);

    private final CircuitBreakerRegistry registry;
    private final Set<String> instrumented = ConcurrentHashMap.newKeySet();

    public WebhookCircuitBreakers(AppProperties properties) {
        AppProperties.Webhooks.CircuitBreaker config = properties.getWebhooks().getCircuitBreaker();
        CircuitBreakerConfig breakerConfig = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(config.getSlidingWindowSize())
                .minimumNumberOfCalls(config.getMinimumNumberOfCalls())
                .failureRateThreshold(config.getFailureRateThreshold())
                .waitDurationInOpenState(config.getWaitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(config.getPermittedNumberOfCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();
        this.registry = CircuitBreakerRegistry.of(breakerConfig);
    }

    public CircuitBreaker forUrl(String url) {
        String name = "webhook:" + url;
        CircuitBreaker circuitBreaker = registry.circuitBreaker(name);
        if (instrumented.add(name)) {
            circuitBreaker.getEventPublisher().onStateTransition(event -> log.warn(
                    "CircuitBreaker '{}' transitioned from {} to {}",
                    name, event.getStateTransition().getFromState(), event.getStateTransition().getToState()));
        }
        return circuitBreaker;
    }
}
