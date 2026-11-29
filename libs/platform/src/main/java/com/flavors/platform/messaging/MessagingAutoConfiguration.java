package com.flavors.platform.messaging;

import com.flavors.platform.inbox.InboxService;
import com.flavors.platform.outbox.EventCodec;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a service needs to consume messages reliably: the shared exchanges, {@link MessagingTopology} to declare its
 * queues, the inbox and the codec, and {@link EventConsumer.Factory} to build one consumer per queue. It does not need
 * {@code PlatformAutoConfiguration}, so the monolith (which keeps its own audit and idempotency copies) switches
 * this one on by itself.
 */
@AutoConfiguration(afterName = "org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration")
@ConditionalOnClass(RabbitTemplate.class)
@EnableConfigurationProperties(MessagingProperties.class)
public class MessagingAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    MessagingTopology messagingTopology(MessagingProperties properties) {
        return new MessagingTopology(properties);
    }

    /** The four exchanges. Spring's RabbitAdmin declares them on the first connection, together with every queue bean. */
    @Bean
    Declarables flavorsExchanges(MessagingTopology topology) {
        return topology.exchanges();
    }

    @Bean
    @ConditionalOnMissingBean
    InboxService inboxService(JdbcTemplate jdbc) {
        return new InboxService(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean
    EventCodec eventCodec(JsonMapper json) {
        return new EventCodec(json);
    }

    @Bean
    @ConditionalOnMissingBean
    EventConsumer.Factory eventConsumerFactory(InboxService inbox, EventCodec codec, RabbitTemplate rabbit,
                                               MessagingProperties properties) {
        return new EventConsumer.Factory(inbox, codec, rabbit, properties);
    }
}
