package com.flavors.platform.messaging;

import com.flavors.contracts.Exchanges;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.contracts.events.v1.CreatorProfileReviewedV1;
import com.flavors.contracts.events.v1.PaymentEscrowHeldV1;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Exchange;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;

/**
 * The RabbitMQ topology of the money flow (design section 3.4), built the same way for every consumer:
 *
 * <pre>
 *   flavors.events / flavors.commands --(routing keys)--> &lt;queue&gt;        quorum, durable, dead-letters to flavors.dlx
 *   flavors.retry  --(&lt;queue&gt;.retry.&lt;delay&gt;)--> &lt;queue&gt;.retry.&lt;delay&gt;  TTL queue, expires back into &lt;queue&gt;
 *   flavors.dlx    --(&lt;queue&gt;)--> &lt;queue&gt;.dlq                        where a message ends after its attempts
 * </pre>
 *
 * A consumer that cannot apply a message yet (or failed) republishes it to {@code flavors.retry} with a growing delay
 * ({@link EventConsumer}); nothing blocks the queue while it waits.
 */
public class MessagingTopology {

    public static final String OFFER_EVENTS_QUEUE = "offer.events-in";
    public static final String NOTIFICATION_EVENTS_QUEUE = "notification.events-in";

    private final MessagingProperties properties;

    public MessagingTopology(MessagingProperties properties) {
        this.properties = properties;
    }

    /** The four shared exchanges. Declared by every service; declaring an existing exchange is a no-op. */
    public Declarables exchanges() {
        return new Declarables(
                ExchangeBuilder.topicExchange(Exchanges.EVENTS).durable(true).build(),
                ExchangeBuilder.topicExchange(Exchanges.COMMANDS).durable(true).build(),
                new DirectExchange(Exchanges.RETRY, true, false),
                new DirectExchange(Exchanges.DEAD_LETTER, true, false));
    }

    /** Both campaign and offer declare this durable subscription, including when offer is offline at publish time. */
    public Declarables offerEventsQueue() {
        return consumerQueue(OFFER_EVENTS_QUEUE, Exchanges.EVENTS, true, CampaignStatusChangedV1.TYPE);
    }

    /**
     * Campaign, payment and notification all declare this durable subscription (EEC-103, EEC-107), so an event committed
     * while notification is offline, or before it first starts, waits in the queue instead of being dropped.
     */
    public Declarables notificationEventsQueue() {
        return consumerQueue(NOTIFICATION_EVENTS_QUEUE, Exchanges.EVENTS, false, CampaignStatusChangedV1.TYPE,
                PaymentEscrowHeldV1.TYPE, CreatorProfileReviewedV1.TYPE);
    }

    /**
     * Everything one consumer queue needs.
     *
     * @param queue        the queue name, {@code <service>.<name>}; also the inbox consumer name
     * @param exchange     {@link Exchanges#EVENTS} or {@link Exchanges#COMMANDS}
     * @param singleActive true to keep strict order across replicas (one consumer reads at a time)
     * @param routingKeys  topic patterns to bind, for example {@code payment.cmd.*}
     */
    public Declarables consumerQueue(String queue, String exchange, boolean singleActive, String... routingKeys) {
        List<Declarable> declarables = new ArrayList<>();
        QueueBuilder main = QueueBuilder.durable(queue).quorum()
                .deadLetterExchange(Exchanges.DEAD_LETTER).deadLetterRoutingKey(queue)
                .deliveryLimit(properties.deliveryLimit());
        if (singleActive) {
            main.singleActiveConsumer();
        }
        declarables.add(main.build());
        Exchange source = ExchangeBuilder.topicExchange(exchange).durable(true).build();
        for (String key : routingKeys) {
            declarables.add(new Binding(queue, Binding.DestinationType.QUEUE, source.getName(), key, null));
        }
        declarables.add(QueueBuilder.durable(queue + ".dlq").quorum().build());
        declarables.add(new Binding(queue + ".dlq", Binding.DestinationType.QUEUE, Exchanges.DEAD_LETTER, queue, null));
        for (Duration delay : properties.retryDelays().stream().distinct().toList()) {
            String retry = retryQueue(queue, delay);
            declarables.add(QueueBuilder.durable(retry).ttl((int) delay.toMillis())
                    .deadLetterExchange("").deadLetterRoutingKey(queue).build());
            declarables.add(new Binding(retry, Binding.DestinationType.QUEUE, Exchanges.RETRY, retry, null));
        }
        return new Declarables(declarables);
    }

    /** {@code payment.commands.retry.30s}: the delay is part of the name. */
    public static String retryQueue(String queue, Duration delay) {
        return queue + ".retry." + (delay.toMillis() % 1000 == 0 ? delay.toSeconds() + "s" : delay.toMillis() + "ms");
    }

    /** Used by tests and by {@link Queue}-typed consumers that need the plain queue object. */
    public static Queue plain(String queue) {
        return new Queue(queue, true);
    }
}
