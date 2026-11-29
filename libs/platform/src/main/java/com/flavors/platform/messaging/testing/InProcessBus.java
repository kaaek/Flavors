package com.flavors.platform.messaging.testing;

import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.Exchanges;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.MessagePublisher;
import com.flavors.platform.outbox.EventCodec;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A stand-in for RabbitMQ in tests: it carries the rows of the {@code outbox} table straight to the
 * {@link EventConsumer}s whose bindings match, in outbox order, exactly as the relay and the broker would, and it plays
 * the retry and dead-letter queues. Nothing here is used in production.
 *
 * <p>A test creates one as its {@link MessagePublisher}, does its business change (which writes the outbox), then calls
 * {@link #drain()} to let every consumer run. "The broker is down" is simply not calling it; a duplicate delivery is
 * {@link #redeliver(String)}.
 */
public class InProcessBus implements MessagePublisher {

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final EventCodec codec;
    private final TransactionTemplate tx;
    private final ObjectProvider<EventConsumer> consumers;
    private final List<Parked> parked = new ArrayList<>();
    private final List<Message> deadLetters = new ArrayList<>();
    private final List<Message> delivered = new ArrayList<>();

    private record Parked(String queue, Message message) {
    }

    public InProcessBus(JdbcTemplate jdbc, JsonMapper json, EventCodec codec, PlatformTransactionManager tm,
                        ObjectProvider<EventConsumer> consumers) {
        this.jdbc = jdbc;
        this.json = json;
        this.codec = codec;
        this.tx = new TransactionTemplate(tm);
        this.consumers = consumers;
    }

    /** Called by a consumer that parks a message for a retry or gives up on it. */
    @Override
    public synchronized void publish(String exchange, String routingKey, Message message) {
        if (Exchanges.RETRY.equals(exchange)) {
            parked.add(new Parked(routingKey.substring(0, routingKey.indexOf(".retry.")), message));
        } else if (Exchanges.DEAD_LETTER.equals(exchange)) {
            deadLetters.add(message);
        } else {
            throw new IllegalArgumentException("Unexpected republish to " + exchange);
        }
    }

    /** Messages waiting in a retry queue. */
    public synchronized List<Message> parked() {
        return parked.stream().map(Parked::message).toList();
    }

    /** Messages in a dead-letter queue. */
    public synchronized List<Message> deadLetters() {
        return List.copyOf(deadLetters);
    }

    /** Every message handed to a consumer so far, in order (the retries included). */
    public synchronized List<Message> delivered() {
        return List.copyOf(delivered);
    }

    /** Forgets what was recorded (not the outbox rows). */
    public synchronized void reset() {
        parked.clear();
        deadLetters.clear();
        delivered.clear();
    }

    /**
     * Delivers the outbox, then whatever was parked for a retry, and repeats until nothing moves. A message that keeps
     * failing ends in {@link #deadLetters()}.
     *
     * @return how many deliveries were made
     */
    public int drain() {
        int total = 0;
        for (int round = 0; round < 200; round++) {
            int moved = deliverOutbox() + releaseParked();
            total += moved;
            if (moved == 0) {
                return total;
            }
        }
        throw new IllegalStateException("The bus did not settle after 200 rounds: a message loop?");
    }

    /** Marks the unpublished outbox rows published and delivers them once, in order; retries stay parked. */
    public int deliverOutbox() {
        List<Message> messages = tx.execute(status -> {
            List<Message> rows = jdbc.query("""
                    SELECT seq, message_id, type, version, correlation_id, aggregate_type, aggregate_id, state_version,
                           occurred_at, payload::text
                    FROM outbox WHERE published_at IS NULL ORDER BY seq
                    """, (rs, i) -> {
                JsonNode payload = json.readTree(rs.getString(10));
                var envelope = new EventEnvelope<>(rs.getObject(2, UUID.class), rs.getString(3), rs.getInt(4),
                        rs.getString(5), rs.getObject(9, OffsetDateTime.class).toInstant(), rs.getString(6),
                        rs.getString(7), rs.getObject(8, Long.class), payload);
                return message(envelope);
            });
            jdbc.update("UPDATE outbox SET published_at = now(), attempts = attempts + 1 WHERE published_at IS NULL");
            return rows;
        });
        int count = 0;
        for (Message message : messages) {
            count += deliverToMatching(message);
        }
        return count;
    }

    /** Puts every parked message back on its queue, as the retry queue's TTL would. */
    public int releaseParked() {
        List<Parked> now;
        synchronized (this) {
            now = new ArrayList<>(parked);
            parked.clear();
        }
        int count = 0;
        for (Parked p : now) {
            consumers.stream().filter(c -> c.queue().equals(p.queue())).forEach(c -> deliver(c, p.message()));
            count++;
        }
        return count;
    }

    /** Delivers the message of an outbox row once more, as a broker does after a lost acknowledgement. */
    public int redeliver(String messageId) {
        List<Message> again = delivered().stream()
                .filter(m -> messageId.equals(m.getMessageProperties().getMessageId())).toList();
        if (again.isEmpty()) {
            throw new IllegalArgumentException("No delivered message " + messageId);
        }
        return deliverToMatching(again.get(0));
    }

    private int deliverToMatching(Message message) {
        String type = message.getMessageProperties().getType();
        int count = 0;
        for (EventConsumer consumer : consumers.stream().toList()) {
            if (consumer.accepts(type)) {
                deliver(consumer, message);
                count++;
            }
        }
        return count;
    }

    private void deliver(EventConsumer consumer, Message message) {
        synchronized (this) {
            delivered.add(message);
        }
        consumer.dispatch(message);
    }

    private Message message(EventEnvelope<?> envelope) {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setMessageId(envelope.messageId().toString());
        props.setType(envelope.type());
        props.setCorrelationId(envelope.correlationId());
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        return MessageBuilder.withBody(codec.encode(envelope)).andProperties(props).build();
    }
}
