package com.crubellati.pixgateway.messaging;

public interface MessageBus {

    void publish(String queue, String payload);
}
