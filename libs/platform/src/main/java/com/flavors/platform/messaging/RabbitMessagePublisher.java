package com.flavors.platform.messaging;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/** Publishes with a publisher confirm, so a message is never acknowledged on the old queue before it is safe on the new. */
public class RabbitMessagePublisher implements MessagePublisher {

    private static final long CONFIRM_TIMEOUT_MS = 5000;

    private final RabbitTemplate rabbit;

    public RabbitMessagePublisher(RabbitTemplate rabbit) {
        this.rabbit = rabbit;
    }

    @Override
    public void publish(String exchange, String routingKey, Message message) {
        rabbit.invoke(operations -> {
            operations.send(exchange, routingKey, message);
            operations.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MS);
            return null;
        });
    }
}
