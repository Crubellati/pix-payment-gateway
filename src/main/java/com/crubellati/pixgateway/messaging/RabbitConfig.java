package com.crubellati.pixgateway.messaging;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(name = "app.messaging.mode", havingValue = "rabbit")
public class RabbitConfig {

    public static final String EXCHANGE = "pix.events";

    @Bean
    public DirectExchange pixExchange() {
        return ExchangeBuilder.directExchange(EXCHANGE).durable(true).build();
    }

    /*
     * Consumer queues are declared with a dead-letter exchange (pix.events) + routing key "webhook.dlq":
     * messages that exhaust the listener retry policy (spring.rabbitmq.listener.simple.retry.*) and are
     * rejected are automatically routed to the webhook.dlq queue instead of being silently discarded.
     */
    @Bean
    public Queue pspWebhooksQueue() {
        return QueueBuilder.durable(QueueNames.PSP_WEBHOOKS)
                .deadLetterExchange(EXCHANGE)
                .deadLetterRoutingKey(QueueNames.WEBHOOK_DLQ)
                .build();
    }

    @Bean
    public Queue webhookFanoutQueue() {
        return QueueBuilder.durable(QueueNames.WEBHOOK_FANOUT)
                .deadLetterExchange(EXCHANGE)
                .deadLetterRoutingKey(QueueNames.WEBHOOK_DLQ)
                .build();
    }

    @Bean
    public Queue webhookDeliveriesQueue() {
        return QueueBuilder.durable(QueueNames.WEBHOOK_DELIVERIES)
                .deadLetterExchange(EXCHANGE)
                .deadLetterRoutingKey(QueueNames.WEBHOOK_DLQ)
                .build();
    }

    @Bean
    public Queue webhookDlqQueue() {
        return QueueBuilder.durable(QueueNames.WEBHOOK_DLQ).build();
    }

    @Bean
    public Binding pspWebhooksBinding(DirectExchange pixExchange, Queue pspWebhooksQueue) {
        return BindingBuilder.bind(pspWebhooksQueue).to(pixExchange).with(QueueNames.PSP_WEBHOOKS);
    }

    @Bean
    public Binding webhookFanoutBinding(DirectExchange pixExchange, Queue webhookFanoutQueue) {
        return BindingBuilder.bind(webhookFanoutQueue).to(pixExchange).with(QueueNames.WEBHOOK_FANOUT);
    }

    @Bean
    public Binding webhookDeliveriesBinding(DirectExchange pixExchange, Queue webhookDeliveriesQueue) {
        return BindingBuilder.bind(webhookDeliveriesQueue).to(pixExchange).with(QueueNames.WEBHOOK_DELIVERIES);
    }

    @Bean
    public Binding webhookDlqBinding(DirectExchange pixExchange, Queue webhookDlqQueue) {
        return BindingBuilder.bind(webhookDlqQueue).to(pixExchange).with(QueueNames.WEBHOOK_DLQ);
    }

    @Bean
    public MessageBus rabbitMessageBus(RabbitTemplate rabbitTemplate) {
        return new RabbitMessageBus(rabbitTemplate);
    }
}
