package com.flavors.platform.messaging;

import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.Exchanges;
import com.flavors.platform.inbox.InboxService;
import com.flavors.platform.outbox.EventCodec;
import com.flavors.platform.web.CorrelationContext;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * The consuming side of the outbox pattern, for one queue. A service defines one per queue and gives the
 * {@code @RabbitListener} method one line: {@code consumer.dispatch(message)}.
 *
 * <p>For each message it: decodes the envelope; sets the correlation id so everything the handler writes (audit, outbox)
 * carries it on; runs the handler inside the inbox transaction ({@link InboxService#runOnce}), so a redelivered message is
 * a no-op and a failing one leaves no trace; and, when the handler fails or says {@link RetryLaterException}, parks the
 * message in a retry queue with a growing delay, and in the dead-letter queue once {@link MessagingProperties#maxAttempts()}
 * deliveries were used. {@code dispatch} returns normally in all of those cases (the original is acknowledged), so a
 * message that cannot be applied never blocks the queue. It throws only if even the republish failed, and the broker then
 * dead-letters the original.
 */
public class EventConsumer {

    static final String ATTEMPT_HEADER = "x-flavors-attempt";
    static final String ERROR_HEADER = "x-flavors-error";
    private static final Logger log = LoggerFactory.getLogger(EventConsumer.class);

    private record Registration<T>(Class<T> payloadType, EventHandler<T> handler) {
    }

    private final String queue;
    private final List<String> bindings;
    private final Map<String, Registration<?>> handlers;
    private final InboxService inbox;
    private final EventCodec codec;
    private final RabbitTemplate rabbit;
    private final MessagingProperties properties;

    private EventConsumer(Builder builder) {
        this.queue = builder.queue;
        this.bindings = List.copyOf(builder.bindings);
        this.handlers = Map.copyOf(builder.handlers);
        this.inbox = builder.factory.inbox;
        this.codec = builder.factory.codec;
        this.rabbit = builder.factory.rabbit;
        this.properties = builder.factory.properties;
    }

    public String queue() {
        return queue;
    }

    /** The routing-key patterns this queue is bound with (tests use them to route messages without a broker). */
    public List<String> bindings() {
        return bindings;
    }

    /** True while the queue's routing keys include this type (topic patterns: {@code *} one word, {@code #} many). */
    public boolean accepts(String type) {
        return bindings.stream().anyMatch(pattern -> RoutingKeys.matches(pattern, type));
    }

    /** Handles one message from the queue. See the class comment for what happens on a failure. */
    public void dispatch(Message message) {
        MessageProperties props = message.getMessageProperties();
        String type = props.getType();
        Registration<?> registration = type == null ? null : handlers.get(type);
        if (registration == null) {
            log.error("Queue {} received a message of type {} it has no handler for: dead-lettered", queue, type);
            deadLetter(message, "no handler for type " + type);
            return;
        }
        EventEnvelope<?> envelope;
        try {
            envelope = decode(message, registration);
        } catch (RuntimeException e) {
            log.error("Queue {} could not decode a {} message: dead-lettered ({})", queue, type, e.toString());
            deadLetter(message, "undecodable: " + e);
            return;
        }
        String previous = CorrelationContext.current();
        if (envelope.correlationId() != null) {
            CorrelationContext.set(envelope.correlationId());
        }
        try {
            run(envelope, registration);
        } catch (RuntimeException e) {
            fail(message, e);
        } finally {
            if (previous == null) {
                CorrelationContext.clear();
            } else {
                CorrelationContext.set(previous);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private <T> EventEnvelope<T> decode(Message message, Registration<T> registration) {
        return codec.decode(message.getBody(), registration.payloadType());
    }

    @SuppressWarnings("unchecked")
    private <T> void run(EventEnvelope<?> envelope, Registration<T> registration) {
        EventEnvelope<T> typed = (EventEnvelope<T>) envelope;
        inbox.runOnce(queue, envelope.messageId(), envelope.type(), () -> {
            try {
                registration.handler().handle(typed);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private void fail(Message message, Throwable error) {
        int attempt = attemptOf(message);
        boolean later = error instanceof RetryLaterException;
        if (attempt >= properties.maxAttempts()) {
            log.error("ALERT: message {} ({}) on {} failed {} times and is dead-lettered: {}",
                    message.getMessageProperties().getMessageId(), message.getMessageProperties().getType(), queue,
                    attempt, error.toString());
            deadLetter(message, error.toString());
            return;
        }
        Duration delay = properties.retryDelays().get(Math.min(attempt - 1, properties.retryDelays().size() - 1));
        if (later) {
            log.info("Message {} ({}) on {} cannot be applied yet ({}); retrying in {}",
                    message.getMessageProperties().getMessageId(), message.getMessageProperties().getType(), queue,
                    error.getMessage(), delay);
        } else {
            log.warn("Message {} ({}) on {} failed (attempt {}), retrying in {}: {}",
                    message.getMessageProperties().getMessageId(), message.getMessageProperties().getType(), queue,
                    attempt, delay, error.toString());
        }
        String retryQueue = MessagingTopology.retryQueue(queue, delay);
        publish(Exchanges.RETRY, retryQueue, copy(message, attempt + 1, null));
    }

    private void deadLetter(Message message, String error) {
        publish(Exchanges.DEAD_LETTER, queue, copy(message, attemptOf(message), error));
    }

    private void publish(String exchange, String routingKey, Message message) {
        rabbit.invoke(operations -> {
            operations.send(exchange, routingKey, message);
            operations.waitForConfirmsOrDie(5000);
            return null;
        });
    }

    private static int attemptOf(Message message) {
        Object value = message.getMessageProperties().getHeaders().get(ATTEMPT_HEADER);
        return value instanceof Number number ? number.intValue() : 1;
    }

    private static Message copy(Message message, int attempt, String error) {
        MessageProperties source = message.getMessageProperties();
        Map<String, Object> headers = new LinkedHashMap<>(source.getHeaders());
        headers.remove("x-death");
        headers.put(ATTEMPT_HEADER, attempt);
        if (error != null) {
            headers.put(ERROR_HEADER, error.length() <= 1000 ? error : error.substring(0, 1000));
        }
        MessageProperties props = new MessageProperties();
        props.setContentType(source.getContentType());
        props.setMessageId(source.getMessageId());
        props.setType(source.getType());
        props.setCorrelationId(source.getCorrelationId());
        props.setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
        headers.forEach(props::setHeader);
        return MessageBuilder.withBody(message.getBody()).andProperties(props).build();
    }

    /** Creates {@link EventConsumer}s with the platform beans already wired in. */
    public static class Factory {

        private final InboxService inbox;
        private final EventCodec codec;
        private final RabbitTemplate rabbit;
        private final MessagingProperties properties;

        public Factory(InboxService inbox, EventCodec codec, RabbitTemplate rabbit, MessagingProperties properties) {
            this.inbox = inbox;
            this.codec = codec;
            this.rabbit = rabbit;
            this.properties = properties;
        }

        /** @param bindings the routing-key patterns the queue is bound to (see {@link MessagingTopology#consumerQueue}) */
        public Builder forQueue(String queue, String... bindings) {
            return new Builder(this, queue, List.of(bindings));
        }
    }

    public static class Builder {

        private final Factory factory;
        private final String queue;
        private final List<String> bindings;
        private final Map<String, Registration<?>> handlers = new LinkedHashMap<>();

        private Builder(Factory factory, String queue, List<String> bindings) {
            this.factory = factory;
            this.queue = queue;
            this.bindings = bindings;
        }

        /** Handles messages of {@code type} (the envelope's type, which is also the routing key). */
        public <T> Builder on(String type, Class<T> payloadType, EventHandler<T> handler) {
            handlers.put(type, new Registration<>(payloadType, handler));
            return this;
        }

        public EventConsumer build() {
            return new EventConsumer(this);
        }
    }
}
