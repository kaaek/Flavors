package com.flavors.proof.messaging;

import com.flavors.contracts.Exchanges;
import com.flavors.contracts.events.v1.CampaignProofSubmissionRefusedV1;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.MessagingTopology;
import com.flavors.proof.service.DeliveryProofService;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * What the proof service hears from campaign (saga S2): a refusal of a submission it sent. The matching
 * {@code campaign.proof-submission-accepted} needs no action here (campaign's status is read when it is needed), so it
 * is not bound.
 */
@Configuration(proxyBeanMethods = false)
public class ProofMessaging {

    public static final String QUEUE = "proof.events-in";

    @Bean
    Declarables proofQueue(MessagingTopology topology) {
        return topology.consumerQueue(QUEUE, Exchanges.EVENTS, false, CampaignProofSubmissionRefusedV1.TYPE);
    }

    @Bean
    EventConsumer proofEventConsumer(EventConsumer.Factory factory, DeliveryProofService proofs) {
        return factory.forQueue(QUEUE, CampaignProofSubmissionRefusedV1.TYPE)
                .on(CampaignProofSubmissionRefusedV1.TYPE, CampaignProofSubmissionRefusedV1.class,
                        event -> proofs.compensateRefusedSubmission(event.payload().submissionId(),
                                event.payload().reason()))
                .build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "flavors.platform.messaging", name = "consumers-enabled", matchIfMissing = true)
    ProofQueueListener proofQueueListener(EventConsumer proofEventConsumer) {
        return new ProofQueueListener(proofEventConsumer);
    }

    static class ProofQueueListener {

        private final EventConsumer consumer;

        ProofQueueListener(EventConsumer consumer) {
            this.consumer = consumer;
        }

        @RabbitListener(queues = QUEUE)
        void onMessage(Message message) {
            consumer.dispatch(message);
        }
    }
}
