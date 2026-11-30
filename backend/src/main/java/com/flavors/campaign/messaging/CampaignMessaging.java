package com.flavors.campaign.messaging;

import com.flavors.contracts.Exchanges;
import com.flavors.contracts.events.v1.PaymentCommandRejectedV1;
import com.flavors.contracts.events.v1.PaymentDisputeSettledV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.contracts.events.v1.PaymentPayoutConfirmedV1;
import com.flavors.contracts.events.v1.ProofSubmissionSubmittedV1;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.MessagingTopology;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Campaign's queue of facts from the other services (money-flow design section 3.4): one queue read by one consumer at a
 * time, so facts about a campaign are applied in the order they happened.
 */
@Configuration(proxyBeanMethods = false)
public class CampaignMessaging {

    public static final String QUEUE = "campaign.events-in";

    @Bean
    Declarables campaignQueue(MessagingTopology topology) {
        return topology.consumerQueue(QUEUE, Exchanges.EVENTS, true, ProofSubmissionSubmittedV1.TYPE,
                PaymentPayoutConfirmedV1.TYPE, PaymentCommandRejectedV1.TYPE, PaymentEscrowRefundedV1.TYPE,
                PaymentDisputeSettledV1.TYPE);
    }

    @Bean
    Declarables offerCampaignEventsQueue(MessagingTopology topology) {
        return topology.offerEventsQueue();
    }

    /** Declared here too, so the notification service never misses an event published before it first starts. */
    @Bean
    Declarables notificationCampaignEventsQueue(MessagingTopology topology) {
        return topology.notificationEventsQueue();
    }

    @Bean
    EventConsumer campaignEventConsumer(EventConsumer.Factory factory, CampaignEventHandlers handlers,
                                        DisputeEventHandlers disputeHandlers) {
        return factory.forQueue(QUEUE, ProofSubmissionSubmittedV1.TYPE, PaymentPayoutConfirmedV1.TYPE,
                        PaymentCommandRejectedV1.TYPE, PaymentEscrowRefundedV1.TYPE, PaymentDisputeSettledV1.TYPE)
                .on(ProofSubmissionSubmittedV1.TYPE, ProofSubmissionSubmittedV1.class, handlers::onProofSubmitted)
                .on(PaymentPayoutConfirmedV1.TYPE, PaymentPayoutConfirmedV1.class, handlers::onPayoutConfirmed)
                .on(PaymentCommandRejectedV1.TYPE, PaymentCommandRejectedV1.class, handlers::onCommandRejected)
                .on(PaymentEscrowRefundedV1.TYPE, PaymentEscrowRefundedV1.class, handlers::onEscrowRefunded)
                .on(PaymentDisputeSettledV1.TYPE, PaymentDisputeSettledV1.class, disputeHandlers::onDisputeSettled)
                .build();
    }

    /** The only code that reads the queue. Off with {@code flavors.platform.messaging.consumers-enabled=false}. */
    @Bean
    @ConditionalOnProperty(prefix = "flavors.platform.messaging", name = "consumers-enabled", matchIfMissing = true)
    CampaignQueueListener campaignQueueListener(EventConsumer campaignEventConsumer) {
        return new CampaignQueueListener(campaignEventConsumer);
    }

    static class CampaignQueueListener {

        private final EventConsumer consumer;

        CampaignQueueListener(EventConsumer consumer) {
            this.consumer = consumer;
        }

        @RabbitListener(queues = QUEUE)
        void onMessage(Message message) {
            consumer.dispatch(message);
        }
    }
}
