package com.crubellati.pixgateway.messaging;

import org.springframework.amqp.rabbit.core.RabbitTemplate;

public class RabbitMessageBus implements MessageBus {

    private final RabbitTemplate rabbitTemplate;

    public RabbitMessageBus(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    @Override
    public void publish(String queue, String payload) {
        rabbitTemplate.convertAndSend(RabbitConfig.EXCHANGE, queue, payload);
    }
}
