package com.flavors.notification;

import com.flavors.contracts.Exchanges;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.entity.Notification;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.MessagingTopology;
import com.flavors.repository.NotificationRepository;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class NotificationMessaging {

    static final String QUEUE = "notification.campaign-events";
    private static final String PROOF_SUBMITTED = "PROOF_SUBMITTED";

    @Bean
    Declarables notificationCampaignQueue(MessagingTopology topology) {
        return topology.consumerQueue(QUEUE, Exchanges.EVENTS, false, CampaignStatusChangedV1.TYPE);
    }

    @Bean
    EventConsumer notificationCampaignConsumer(EventConsumer.Factory factory, NotificationRepository notifications) {
        return factory.forQueue(QUEUE, CampaignStatusChangedV1.TYPE)
                .on(CampaignStatusChangedV1.TYPE, CampaignStatusChangedV1.class, event -> {
                    var change = event.payload();
                    // Other campaign transitions still use their existing notification writers.
                    if (PROOF_SUBMITTED.equals(change.toStatus())) {
                        notifications.save(new Notification(change.brandId(), change.campaignId(), PROOF_SUBMITTED,
                                "The delivery proof for campaign " + change.name() + " is ready to review."));
                    }
                }).build();
    }

    @Bean
    NotificationListener notificationListener(EventConsumer notificationCampaignConsumer) {
        return new NotificationListener(notificationCampaignConsumer);
    }

    record NotificationListener(EventConsumer consumer) {

        @RabbitListener(queues = QUEUE)
        void onMessage(Message message) {
            consumer.dispatch(message);
        }
    }
}
