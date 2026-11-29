package com.flavors.platform.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.Exchanges;
import com.flavors.contracts.MessageIds;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.contracts.events.v1.TemplatePingV1;
import com.flavors.platform.outbox.EventCodec;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.platform.web.CorrelationContext;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The messaging foundation against a real Postgres and RabbitMQ: the outbox publishes commands and events to their
 * exchanges (with the correlation id), a consumer applies each message once, a failing or "not yet" message is parked in
 * a retry queue and comes back, and a message that keeps failing ends in the dead-letter queue.
 */
@SpringBootTest(classes = MessagingIT.App.class, properties = {
        "flavors.platform.outbox.poll-interval=100ms",
        "flavors.platform.messaging.retry-delays=1s",
        "flavors.platform.messaging.max-attempts=3",
        "spring.rabbitmq.publisher-confirm-type=correlated",
        "spring.flyway.enabled=false",
        "flavors.platform.security.jwks-uri=http://localhost:1/jwks.json",
        "flavors.platform.revocation.enabled=false"})
class MessagingIT {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));
    static final RabbitMQContainer RABBIT = new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-alpine"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        POSTGRES.start();
        RABBIT.start();
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
    }

    @SpringBootApplication
    static class App {

        static final String EVENTS_QUEUE = "it.events";
        static final String COMMANDS_QUEUE = "it.commands";

        @Bean
        Declarables itTopology(MessagingTopology topology) {
            Declarables events = topology.consumerQueue(EVENTS_QUEUE, Exchanges.EVENTS, false, "template.ping");
            Declarables commands = topology.consumerQueue(COMMANDS_QUEUE, Exchanges.COMMANDS, true, "payment.cmd.*");
            var all = new java.util.ArrayList<>(events.getDeclarables());
            all.addAll(commands.getDeclarables());
            return new Declarables(all);
        }

        @Bean
        Probe probe(EventConsumer.Factory factory) {
            return new Probe(factory);
        }
    }

    /** Records what its handlers saw, and fails on demand. */
    @Component
    static class Probe {

        final List<String> pings = new CopyOnWriteArrayList<>();
        final List<String> pingCorrelations = new CopyOnWriteArrayList<>();
        final List<Long> freezes = new CopyOnWriteArrayList<>();
        final AtomicInteger failuresLeft = new AtomicInteger();
        final AtomicInteger notYetLeft = new AtomicInteger();
        final EventConsumer events;
        final EventConsumer commands;

        Probe(EventConsumer.Factory factory) {
            this.events = factory.forQueue(App.EVENTS_QUEUE, "template.ping")
                    .on(TemplatePingV1.TYPE, TemplatePingV1.class, event -> {
                        if (event.payload().note().startsWith("fail") && failuresLeft.getAndDecrement() > 0) {
                            throw new IllegalStateException("boom");
                        }
                        if (event.payload().note().startsWith("later") && notYetLeft.getAndDecrement() > 0) {
                            throw new RetryLaterException("escrow is still PENDING");
                        }
                        pings.add(event.payload().note());
                        pingCorrelations.add(String.valueOf(CorrelationContext.current()));
                    }).build();
            this.commands = factory.forQueue(App.COMMANDS_QUEUE, "payment.cmd.*")
                    .on(FreezeEscrowV1.TYPE, FreezeEscrowV1.class, event -> freezes.add(event.payload().campaignId()))
                    .build();
        }

        @RabbitListener(queues = App.EVENTS_QUEUE)
        void onEvent(Message message) {
            events.dispatch(message);
        }

        @RabbitListener(queues = App.COMMANDS_QUEUE)
        void onCommand(Message message) {
            commands.dispatch(message);
        }
    }

    @Autowired Probe probe;
    @Autowired OutboxWriter outbox;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired RabbitTemplate rabbit;
    @Autowired EventCodec codec;

    @BeforeEach
    void schema() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS outbox (
                    seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, message_id uuid NOT NULL UNIQUE,
                    type varchar(100) NOT NULL, version integer NOT NULL, correlation_id varchar(100),
                    aggregate_type varchar(64) NOT NULL, aggregate_id varchar(100) NOT NULL, state_version bigint,
                    occurred_at timestamptz NOT NULL, payload jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
                    published_at timestamptz, attempts integer NOT NULL DEFAULT 0, last_error text)""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS inbox (
                    consumer varchar(100) NOT NULL, message_id uuid NOT NULL, type varchar(100),
                    processed_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (consumer, message_id))""");
        probe.pings.clear();
        probe.pingCorrelations.clear();
        probe.freezes.clear();
        probe.failuresLeft.set(0);
        probe.notYetLeft.set(0);
    }

    private void ping(String note, String correlation) {
        if (correlation != null) {
            CorrelationContext.set(correlation);
        }
        try {
            tx.executeWithoutResult(s -> outbox.write(TemplatePingV1.TYPE, 1, "template", "ping", null,
                    new TemplatePingV1(note)));
        } finally {
            CorrelationContext.clear();
        }
    }

    @Test
    void anEventTravelsFromTheOutboxToItsConsumerWithItsCorrelationId() {
        ping("hello", "corr-42");

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(probe.pings).contains("hello"));
        assertThat(probe.pingCorrelations.get(probe.pings.indexOf("hello"))).isEqualTo("corr-42");
    }

    @Test
    void aCommandGoesToTheCommandsExchangeAndAnIdenticalCommandIsWrittenOnce() {
        UUID id = MessageIds.commandId(501, FreezeEscrowV1.TYPE, 4);
        var command = new FreezeEscrowV1(501, "REJECTION", null, 9L, 4);
        boolean[] written = new boolean[3];
        for (int i = 0; i < 3; i++) {
            int n = i;
            tx.executeWithoutResult(s -> written[n] = outbox.writeOnce(id, FreezeEscrowV1.TYPE, 1, "campaign", "501",
                    4L, command));
        }

        assertThat(written).containsExactly(true, false, false);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(probe.freezes).contains(501L));
        assertThat(probe.freezes.stream().filter(c -> c == 501L)).hasSize(1);
    }

    @Test
    void aRedeliveredMessageIsAppliedOnce() {
        var envelope = new EventEnvelope<>(UUID.randomUUID(), TemplatePingV1.TYPE, 1, "c", Instant.now(), "template",
                "ping", null, new TemplatePingV1("twice"));
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setType(TemplatePingV1.TYPE);
        Message message = MessageBuilder.withBody(codec.encode(envelope)).andProperties(props).build();

        rabbit.send(Exchanges.EVENTS, TemplatePingV1.TYPE, message);
        rabbit.send(Exchanges.EVENTS, TemplatePingV1.TYPE, message);
        ping("twice-marker", null);

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(probe.pings).contains("twice-marker"));
        assertThat(probe.pings.stream().filter("twice"::equals)).hasSize(1);
    }

    @Test
    void aFailingMessageIsRetriedLaterAndThenApplied() {
        probe.failuresLeft.set(1);

        ping("fail-once", null);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(probe.pings).contains("fail-once"));
        assertThat(probe.pings.stream().filter("fail-once"::equals)).hasSize(1);
    }

    @Test
    void aMessageThatIsNotYetApplicableWaitsInTheRetryQueueAndIsNotLost() {
        probe.notYetLeft.set(2);

        ping("later", null);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(probe.pings).contains("later"));
    }

    @Test // T28 (a shortened outage): the outbox backlog drains in order after the broker is back, with no loss
    void anOutageOfTheBrokerLeavesTheBacklogInTheOutboxAndItDrainsInOrderAfterwards() {
        var docker = RABBIT.getDockerClient();
        docker.pauseContainerCmd(RABBIT.getContainerId()).exec();
        try {
            for (int i = 0; i < 5; i++) {
                ping("outage-" + i, null);
            }
            org.awaitility.Awaitility.await().pollDelay(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(10)).untilAsserted(
                    () -> assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL "
                            + "AND payload->>'note' LIKE 'outage-%'", Integer.class)).isEqualTo(5));
            assertThat(probe.pings).noneMatch(note -> note.startsWith("outage-"));
        } finally {
            docker.unpauseContainerCmd(RABBIT.getContainerId()).exec();
        }

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(probe.pings.stream()
                .filter(note -> note.startsWith("outage-")).toList())
                .containsExactly("outage-0", "outage-1", "outage-2", "outage-3", "outage-4"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL "
                + "AND payload->>'note' LIKE 'outage-%'", Integer.class)).isZero();
    }

    @Test
    void aMessageThatKeepsFailingEndsInTheDeadLetterQueue() {
        probe.failuresLeft.set(Integer.MAX_VALUE);

        ping("fail-always", null);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            Message dead = rabbit.receive(App.EVENTS_QUEUE + ".dlq");
            assertThat(dead).isNotNull();
            assertThat(new String(dead.getBody())).contains("fail-always");
            assertThat(dead.getMessageProperties().getHeaders()).containsKey("x-flavors-error");
        });
        assertThat(probe.pings).doesNotContain("fail-always");
    }
}
