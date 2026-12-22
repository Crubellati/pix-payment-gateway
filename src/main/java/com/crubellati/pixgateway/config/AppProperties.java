package com.crubellati.pixgateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private final Messaging messaging = new Messaging();
    private final Redis redis = new Redis();
    private final Security security = new Security();
    private final Jwt jwt = new Jwt();
    private final Psp psp = new Psp();
    private final Idempotency idempotency = new Idempotency();
    private final RateLimit rateLimit = new RateLimit();
    private final Outbox outbox = new Outbox();
    private final Charges charges = new Charges();
    private final Webhooks webhooks = new Webhooks();
    private final Retention retention = new Retention();
    private final Demo demo = new Demo();

    public Messaging getMessaging() { return messaging; }
    public Redis getRedis() { return redis; }
    public Security getSecurity() { return security; }
    public Jwt getJwt() { return jwt; }
    public Psp getPsp() { return psp; }
    public Idempotency getIdempotency() { return idempotency; }
    public RateLimit getRateLimit() { return rateLimit; }
    public Outbox getOutbox() { return outbox; }
    public Charges getCharges() { return charges; }
    public Webhooks getWebhooks() { return webhooks; }
    public Retention getRetention() { return retention; }
    public Demo getDemo() { return demo; }

    public static class Security {
        /** Passphrase used to derive the AES-256-GCM key that encrypts webhook secrets at rest. */
        private String webhookSecretKey = "dev-webhook-secret-encryption-key-change-me";
        public String getWebhookSecretKey() { return webhookSecretKey; }
        public void setWebhookSecretKey(String webhookSecretKey) { this.webhookSecretKey = webhookSecretKey; }
    }

    public static class Retention {
        private boolean enabled = true;
        private long intervalMs = 3_600_000L;
        private Duration processedOutboxRetention = Duration.ofDays(7);
        private Duration processedPspEventsRetention = Duration.ofDays(7);
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public long getIntervalMs() { return intervalMs; }
        public void setIntervalMs(long intervalMs) { this.intervalMs = intervalMs; }
        public Duration getProcessedOutboxRetention() { return processedOutboxRetention; }
        public void setProcessedOutboxRetention(Duration processedOutboxRetention) { this.processedOutboxRetention = processedOutboxRetention; }
        public Duration getProcessedPspEventsRetention() { return processedPspEventsRetention; }
        public void setProcessedPspEventsRetention(Duration processedPspEventsRetention) { this.processedPspEventsRetention = processedPspEventsRetention; }
    }

    public static class Messaging {
        /** local | rabbit */
        private String mode = "local";
        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
    }

    public static class Redis {
        private boolean enabled = false;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    public static class Jwt {
        private String secret = "dev-only-jwt-secret-change-me-in-production-0123456789abcdef";
        private Duration expiration = Duration.ofHours(1);
        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
        public Duration getExpiration() { return expiration; }
        public void setExpiration(Duration expiration) { this.expiration = expiration; }
    }

    public static class Psp {
        private String webhookSecret = "dev-psp-webhook-secret-change-me";
        private Duration timestampTolerance = Duration.ofMinutes(5);
        public String getWebhookSecret() { return webhookSecret; }
        public void setWebhookSecret(String webhookSecret) { this.webhookSecret = webhookSecret; }
        public Duration getTimestampTolerance() { return timestampTolerance; }
        public void setTimestampTolerance(Duration timestampTolerance) { this.timestampTolerance = timestampTolerance; }
    }

    public static class Idempotency {
        private Duration ttl = Duration.ofHours(24);
        private Duration lockTtl = Duration.ofSeconds(30);
        private Duration waitTimeout = Duration.ofSeconds(3);
        public Duration getTtl() { return ttl; }
        public void setTtl(Duration ttl) { this.ttl = ttl; }
        public Duration getLockTtl() { return lockTtl; }
        public void setLockTtl(Duration lockTtl) { this.lockTtl = lockTtl; }
        public Duration getWaitTimeout() { return waitTimeout; }
        public void setWaitTimeout(Duration waitTimeout) { this.waitTimeout = waitTimeout; }
    }

    public static class RateLimit {
        private boolean enabled = true;
        private int capacity = 120;
        private Duration window = Duration.ofSeconds(60);
        private int authCapacity = 20;
        private boolean trustForwardedFor = false;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getCapacity() { return capacity; }
        public void setCapacity(int capacity) { this.capacity = capacity; }
        public Duration getWindow() { return window; }
        public void setWindow(Duration window) { this.window = window; }
        public int getAuthCapacity() { return authCapacity; }
        public void setAuthCapacity(int authCapacity) { this.authCapacity = authCapacity; }
        public boolean isTrustForwardedFor() { return trustForwardedFor; }
        public void setTrustForwardedFor(boolean trustForwardedFor) { this.trustForwardedFor = trustForwardedFor; }
    }

    public static class Outbox {
        private long pollIntervalMs = 500;
        private int batchSize = 50;
        public long getPollIntervalMs() { return pollIntervalMs; }
        public void setPollIntervalMs(long pollIntervalMs) { this.pollIntervalMs = pollIntervalMs; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int batchSize) { this.batchSize = batchSize; }
    }

    public static class Charges {
        private long expiryIntervalMs = 30000;
        public long getExpiryIntervalMs() { return expiryIntervalMs; }
        public void setExpiryIntervalMs(long expiryIntervalMs) { this.expiryIntervalMs = expiryIntervalMs; }
    }

    public static class Webhooks {
        private int maxAttempts = 5;
        private Duration connectTimeout = Duration.ofSeconds(3);
        private Duration requestTimeout = Duration.ofSeconds(5);
        private Duration retryBaseDelay = Duration.ofSeconds(5);
        private Duration retryMaxDelay = Duration.ofMinutes(10);
        private long retrySchedulerIntervalMs = 1000;
        private Duration visibilityTimeout = Duration.ofSeconds(60);
        private final CircuitBreaker circuitBreaker = new CircuitBreaker();

        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int maxAttempts) { this.maxAttempts = maxAttempts; }
        public Duration getConnectTimeout() { return connectTimeout; }
        public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
        public Duration getRequestTimeout() { return requestTimeout; }
        public void setRequestTimeout(Duration requestTimeout) { this.requestTimeout = requestTimeout; }
        public Duration getRetryBaseDelay() { return retryBaseDelay; }
        public void setRetryBaseDelay(Duration retryBaseDelay) { this.retryBaseDelay = retryBaseDelay; }
        public Duration getRetryMaxDelay() { return retryMaxDelay; }
        public void setRetryMaxDelay(Duration retryMaxDelay) { this.retryMaxDelay = retryMaxDelay; }
        public long getRetrySchedulerIntervalMs() { return retrySchedulerIntervalMs; }
        public void setRetrySchedulerIntervalMs(long retrySchedulerIntervalMs) { this.retrySchedulerIntervalMs = retrySchedulerIntervalMs; }
        public Duration getVisibilityTimeout() { return visibilityTimeout; }
        public void setVisibilityTimeout(Duration visibilityTimeout) { this.visibilityTimeout = visibilityTimeout; }
        public CircuitBreaker getCircuitBreaker() { return circuitBreaker; }

        public static class CircuitBreaker {
            private int slidingWindowSize = 10;
            private int minimumNumberOfCalls = 5;
            private float failureRateThreshold = 50f;
            private Duration waitDurationInOpenState = Duration.ofSeconds(30);
            private int permittedNumberOfCallsInHalfOpenState = 2;

            public int getSlidingWindowSize() { return slidingWindowSize; }
            public void setSlidingWindowSize(int slidingWindowSize) { this.slidingWindowSize = slidingWindowSize; }
            public int getMinimumNumberOfCalls() { return minimumNumberOfCalls; }
            public void setMinimumNumberOfCalls(int minimumNumberOfCalls) { this.minimumNumberOfCalls = minimumNumberOfCalls; }
            public float getFailureRateThreshold() { return failureRateThreshold; }
            public void setFailureRateThreshold(float failureRateThreshold) { this.failureRateThreshold = failureRateThreshold; }
            public Duration getWaitDurationInOpenState() { return waitDurationInOpenState; }
            public void setWaitDurationInOpenState(Duration waitDurationInOpenState) { this.waitDurationInOpenState = waitDurationInOpenState; }
            public int getPermittedNumberOfCallsInHalfOpenState() { return permittedNumberOfCallsInHalfOpenState; }
            public void setPermittedNumberOfCallsInHalfOpenState(int permittedNumberOfCallsInHalfOpenState) { this.permittedNumberOfCallsInHalfOpenState = permittedNumberOfCallsInHalfOpenState; }
        }
    }

    public static class Demo {
        private boolean enabled = true;
        private String webhookUrl = "http://localhost:8080/api/v1/demo/webhook-sink";
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getWebhookUrl() { return webhookUrl; }
        public void setWebhookUrl(String webhookUrl) { this.webhookUrl = webhookUrl; }
    }
}
