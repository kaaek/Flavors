package com.flavors.support;

import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.EventCodec;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * A stand-in for RabbitMQ in every test context with a database (EEC-95 P2b): campaign, proof and payment talk through
 * the outbox, so a test that exercises a saga does its business change and then calls {@code bus.drain()}, which carries
 * the outbox rows to the consumers that are bound to them, in order, as the relay and the broker would. Until it is called,
 * "the broker is down" and the events wait in the outbox. The real relay, queues, retry and dead-letter topology are tested
 * against RabbitMQ in {@code libs/platform} ({@code MessagingIT}) and by the docker compose end-to-end run.
 */
@TestConfiguration(proxyBeanMethods = false)
public class InProcessBusConfiguration {

    @Bean
    @Primary
    InProcessBus inProcessBus(JdbcTemplate jdbc, JsonMapper json, EventCodec codec, PlatformTransactionManager tm,
                              ObjectProvider<EventConsumer> consumers) {
        return new InProcessBus(jdbc, json, codec, tm, consumers);
    }
}
