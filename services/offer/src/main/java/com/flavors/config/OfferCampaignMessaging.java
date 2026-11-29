package com.flavors.config;

import static com.flavors.platform.messaging.MessagingTopology.OFFER_EVENTS_QUEUE;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.MessagingTopology;
import com.flavors.repository.OfferCampaignStatusRepository;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class OfferCampaignMessaging {

    @Bean
    Declarables offerCampaignEventsQueue(MessagingTopology topology) {
        return topology.offerEventsQueue();
    }

    @Bean
    EventConsumer offerCampaignConsumer(EventConsumer.Factory factory, OfferCampaignStatusRepository campaigns) {
        return factory.forQueue(OFFER_EVENTS_QUEUE, CampaignStatusChangedV1.TYPE)
                .on(CampaignStatusChangedV1.TYPE, CampaignStatusChangedV1.class, event -> {
                    CampaignStatusChangedV1 change = event.payload();
                    CampaignStatus status = CampaignStatus.valueOf(change.toStatus());
                    campaigns.apply(change.campaignId(), change.brandId(), change.creatorId(), status.name(),
                            change.campaignVersion(), change.changedAt());
                }).build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "flavors.platform.messaging", name = "consumers-enabled", matchIfMissing = true)
    OfferCampaignListener offerCampaignListener(EventConsumer offerCampaignConsumer) {
        return new OfferCampaignListener(offerCampaignConsumer);
    }

    record OfferCampaignListener(EventConsumer consumer) {

        @RabbitListener(queues = OFFER_EVENTS_QUEUE)
        void onMessage(Message message) {
            consumer.dispatch(message);
        }
    }
}
