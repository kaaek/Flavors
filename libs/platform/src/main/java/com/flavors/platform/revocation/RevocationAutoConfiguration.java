package com.flavors.platform.revocation;

import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.events.v1.UserSessionsRevokedV1;
import com.flavors.contracts.events.v1.UserStatusChangedV1;
import com.flavors.platform.outbox.EventCodec;
import com.flavors.platform.outbox.OutboxProperties;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AnonymousQueue;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.json.JsonMapper;

/**
 * Gives every service a {@link RevocationDenyList} (the JWT decoder consults it) and, unless switched off,
 * feeds it from identity's events. Each replica needs every event, so each gets its own throw-away queue
 * (auto-delete, exclusive) bound to the shared exchange instead of sharing one durable queue.
 */
@AutoConfiguration(afterName = "org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration")
@EnableConfigurationProperties(RevocationProperties.class)
public class RevocationAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    RevocationDenyList revocationDenyList(RevocationProperties properties, ObjectProvider<Clock> clock) {
        return new RevocationDenyList(properties.retention(), clock.getIfAvailable(Clock::systemUTC));
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(RabbitTemplate.class)
    @ConditionalOnProperty(prefix = "flavors.platform.revocation", name = "enabled", havingValue = "true",
            matchIfMissing = true)
    @Import(RevocationConsumer.class)
    @EnableConfigurationProperties(OutboxProperties.class)
    static class ConsumerConfiguration {

        @Bean
        @ConditionalOnMissingBean(name = "flavorsEventsExchange")
        TopicExchange flavorsEventsExchange(OutboxProperties properties) {
            return new TopicExchange(properties.exchange(), true, false);
        }

        @Bean
        Queue revocationQueue() {
            return new AnonymousQueue();
        }

        @Bean
        Binding revocationSessionsBinding(Queue revocationQueue, TopicExchange flavorsEventsExchange) {
            return BindingBuilder.bind(revocationQueue).to(flavorsEventsExchange).with(UserSessionsRevokedV1.TYPE);
        }

        @Bean
        Binding revocationStatusBinding(Queue revocationQueue, TopicExchange flavorsEventsExchange) {
            return BindingBuilder.bind(revocationQueue).to(flavorsEventsExchange).with(UserStatusChangedV1.TYPE);
        }
    }

    /** Applies identity's events to the deny-list. Duplicates and reordering are harmless (latest instant wins). */
    static class RevocationConsumer {

        private static final Logger log = LoggerFactory.getLogger(RevocationConsumer.class);

        private final RevocationDenyList denyList;
        private final EventCodec codec;

        RevocationConsumer(RevocationDenyList denyList, JsonMapper json) {
            this.denyList = denyList;
            this.codec = new EventCodec(json);
        }

        @RabbitListener(queues = "#{revocationQueue.name}")
        void onEvent(Message message) {
            String type = message.getMessageProperties().getReceivedRoutingKey();
            if (UserSessionsRevokedV1.TYPE.equals(type)) {
                EventEnvelope<UserSessionsRevokedV1> event = codec.decode(message.getBody(), UserSessionsRevokedV1.class);
                denyList.revokeSessions(event.payload().userId(), event.payload().revokedBefore());
            } else if (UserStatusChangedV1.TYPE.equals(type)) {
                EventEnvelope<UserStatusChangedV1> event = codec.decode(message.getBody(), UserStatusChangedV1.class);
                if ("SUSPENDED".equals(event.payload().status())) {
                    denyList.revokeSessions(event.payload().userId(), event.payload().changedAt());
                }
            } else {
                log.warn("Ignoring unexpected message type {} on the revocation queue", type);
            }
        }
    }
}
