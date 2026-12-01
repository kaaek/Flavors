package com.flavors.config;

import com.flavors.platform.messaging.MessagingTopology;
import org.springframework.amqp.core.Declarables;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class CreatorReviewMessaging {
    @Bean
    Declarables notificationEventsQueue(MessagingTopology topology) {
        return topology.notificationEventsQueue();
    }
}
