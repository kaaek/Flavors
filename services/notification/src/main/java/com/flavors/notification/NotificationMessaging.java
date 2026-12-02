package com.flavors.notification;

import static com.flavors.platform.messaging.MessagingTopology.NOTIFICATION_EVENTS_QUEUE;

import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.contracts.events.v1.CreatorProfileReviewedV1;
import com.flavors.contracts.events.v1.PaymentEscrowHeldV1;
import com.flavors.entity.Notification;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.MessagingTopology;
import com.flavors.platform.messaging.RetryLaterException;
import com.flavors.repository.NotificationRepository;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class NotificationMessaging {

    private static final String PROOF_SUBMITTED = "PROOF_SUBMITTED";
    private static final String ESCROW_HELD = "ESCROW_HELD";

    /**
     * Campaign and payment declare the same queue (MessagingTopology), so events published before this service starts
     * wait in it.
     */
    @Bean
    Declarables notificationEventsQueue(MessagingTopology topology) {
        return topology.notificationEventsQueue();
    }

    @Bean
    EventConsumer notificationCampaignConsumer(EventConsumer.Factory factory, NotificationRepository notifications,
                                               NotificationCampaigns campaigns) {
        return factory.forQueue(NOTIFICATION_EVENTS_QUEUE, CampaignStatusChangedV1.TYPE, PaymentEscrowHeldV1.TYPE,
                        CreatorProfileReviewedV1.TYPE)
                .on(CampaignStatusChangedV1.TYPE, CampaignStatusChangedV1.class, event -> {
                    var change = event.payload();
                    campaigns.apply(change.campaignId(), change.brandId(), change.creatorId(), change.name(),
                            change.campaignVersion());
                    // Other campaign transitions still use their existing notification writers (EEC-59 moves them).
                    if (PROOF_SUBMITTED.equals(change.toStatus())) {
                        notifications.save(new Notification(change.brandId(), change.campaignId(), PROOF_SUBMITTED,
                                "The delivery proof for campaign " + change.name() + " is ready to review."));
                    }
                })
                .on(PaymentEscrowHeldV1.TYPE, PaymentEscrowHeldV1.class, event -> {
                    var held = event.payload();
                    var campaign = campaigns.find(held.campaignId())
                            .filter(c -> c.creatorId() != null)
                            // Never a notification without names: wait for campaign.status-changed to fill the copy.
                            .orElseThrow(() -> new RetryLaterException(
                                    "campaign " + held.campaignId() + " is not in the notification copy yet"));
                    if (!campaigns.claimHeldNotifications(held.escrowId(), held.campaignId())) {
                        return; // a repair, a redelivery, or a payment from before EEC-107: they are already written
                    }
                    String message = "The payment for campaign " + campaign.name()
                            + " is held in escrow, and the campaign is active.";
                    notifications.save(new Notification(campaign.brandId(), campaign.campaignId(), ESCROW_HELD,
                            message));
                    notifications.save(new Notification(campaign.creatorId(), campaign.campaignId(), ESCROW_HELD,
                            message));
                })
                .on(CreatorProfileReviewedV1.TYPE, CreatorProfileReviewedV1.class, event -> {
                    var review = event.payload();
                    boolean approved = review.decision() == CreatorProfileReviewedV1.Decision.APPROVED;
                    notifications.save(new Notification(review.creatorId(), null,
                            approved ? "CREATOR_APPROVED" : "CREATOR_REJECTED",
                            approved ? "Your creator profile was approved." : "Your creator profile was rejected."));
                })
                .build();
    }

    @Bean
    NotificationListener notificationListener(EventConsumer notificationCampaignConsumer) {
        return new NotificationListener(notificationCampaignConsumer);
    }

    record NotificationListener(EventConsumer consumer) {

        @RabbitListener(queues = NOTIFICATION_EVENTS_QUEUE)
        void onMessage(Message message) {
            consumer.dispatch(message);
        }
    }
}
