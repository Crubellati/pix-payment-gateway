package com.crubellati.pixgateway.messaging;

public final class QueueNames {

    public static final String PSP_WEBHOOKS = "psp.webhooks";
    public static final String WEBHOOK_FANOUT = "webhook.fanout";
    public static final String WEBHOOK_DELIVERIES = "webhook.deliveries";
    public static final String WEBHOOK_DLQ = "webhook.dlq";

    private QueueNames() {
    }
}
