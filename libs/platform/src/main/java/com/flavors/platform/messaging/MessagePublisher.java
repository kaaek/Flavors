package com.flavors.platform.messaging;

import org.springframework.amqp.core.Message;

/**
 * How a consumer puts a message back on the broker: into a retry queue, or into the dead-letter queue. It is a seam so
 * that tests can run the consumers without a broker ({@code InProcessBus}).
 */
@FunctionalInterface
public interface MessagePublisher {

    /** Returns only once the broker has the message (a failure throws, and the original is then dead-lettered). */
    void publish(String exchange, String routingKey, Message message);
}
