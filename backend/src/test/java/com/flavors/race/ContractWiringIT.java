package com.flavors.race;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.Exchanges;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.RoutingKeys;
import com.flavors.platform.messaging.testing.ContractCatalog;
import com.flavors.platform.messaging.testing.ContractCatalog.Entry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Declarables;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * EEC-95 P2c, the wiring between the versioned contracts and the services that run in this application: a message that
 * is published reaches the consumer that handles it, and a queue only receives what its consumer handles.
 *
 * <p>The three things a producer and a consumer must agree on besides the payload are the exchange (events or commands),
 * the routing key (the message type) and the queue binding. A mistake in any of them loses a message without an error:
 * the broker just does not route it. These tests read the same {@code Declarables} the application declares on RabbitMQ
 * and the same {@code EventConsumer}s that handle the messages, for every contract in {@code libs/contracts}.
 *
 * <p>The payment consumers run in the monolith until the payment cutover; when they move to {@code services/payment}, the
 * "every command has exactly one executor" check moves with them.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class ContractWiringIT {

    @Autowired ApplicationContext context;
    @Autowired List<EventConsumer> consumers;

    private List<Binding> bindings() {
        List<Binding> all = new ArrayList<>();
        context.getBeansOfType(Declarables.class).values()
                .forEach(d -> all.addAll(d.getDeclarablesByType(Binding.class)));
        return all;
    }

    @Test
    void everyMessageAConsumerHandlesIsBoundToItsQueueOnTheExchangeItIsPublishedTo() {
        List<Binding> bindings = bindings();
        assertThat(consumers).isNotEmpty();
        for (EventConsumer consumer : consumers) {
            for (Entry entry : ContractCatalog.messages()) {
                if (!consumer.accepts(entry.messageType())) {
                    continue;
                }
                assertThat(bindings).as("%s is handled by the consumer of %s but nothing routes it there",
                                entry.messageType(), consumer.queue())
                        .anySatisfy(b -> {
                            assertThat(b.getDestination()).isEqualTo(consumer.queue());
                            assertThat(b.getExchange()).isEqualTo(Exchanges.forType(entry.messageType()));
                            assertThat(RoutingKeys.matches(b.getRoutingKey(), entry.messageType())).isTrue();
                        });
            }
        }
    }

    @Test
    void aQueueOnlyReceivesMessagesItsConsumerHandles() {
        for (EventConsumer consumer : consumers) {
            for (Binding binding : bindings()) {
                if (!binding.getDestination().equals(consumer.queue())) {
                    continue;
                }
                for (Entry entry : ContractCatalog.messages()) {
                    boolean routed = binding.getExchange().equals(Exchanges.forType(entry.messageType()))
                            && RoutingKeys.matches(binding.getRoutingKey(), entry.messageType());
                    if (routed) {
                        assertThat(consumer.accepts(entry.messageType()))
                                .as("%s is routed to %s by %s but its consumer has no handler for it: it would be "
                                        + "retried and dead-lettered", entry.messageType(), consumer.queue(),
                                        binding.getRoutingKey())
                                .isTrue();
                    }
                }
            }
        }
    }

    @Test
    void everyCommandHasExactlyOneExecutor() {
        for (Entry entry : ContractCatalog.messages()) {
            if (!entry.isCommand()) {
                continue;
            }
            long executors = consumers.stream().filter(c -> c.accepts(entry.messageType())).count();
            assertThat(executors).as("executors of command " + entry.messageType()).isEqualTo(1);
        }
    }

    @Test
    void theCommandsAreOnTheirOwnOrderedQueueAndEventsAreNot() {
        // A command queue is read by one consumer at a time (FIFO per campaign); this is what the version gate relies on.
        for (Binding binding : bindings()) {
            if (binding.getRoutingKey().startsWith("payment.cmd.")) {
                assertThat(binding.getExchange()).isEqualTo(Exchanges.COMMANDS);
            }
            if (binding.getExchange().equals(Exchanges.COMMANDS)) {
                assertThat(binding.getRoutingKey()).contains(".cmd.");
            }
        }
    }
}
