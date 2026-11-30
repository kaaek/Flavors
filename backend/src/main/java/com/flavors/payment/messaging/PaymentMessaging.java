package com.flavors.payment.messaging;

import com.flavors.contracts.Exchanges;
import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.contracts.commands.v1.ClosePaymentWindowV1;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.commands.v1.SettleDisputeV1;
import com.flavors.contracts.events.v1.CampaignActivatedV1;
import com.flavors.payment.config.ConditionalOnPaymentExecution;
import com.flavors.payment.service.EscrowCommandService;
import com.flavors.payment.service.EscrowSettlementService;
import com.flavors.payment.service.PaymentService;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.MessagingTopology;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * What payment hears (money-flow design section 3.4). Two queues, each read by one consumer at a time so a campaign's
 * commands are applied in the order campaign wrote them:
 * <ul>
 *   <li>{@code payment.commands}: campaign's commands (authorize release, freeze, close the payment window, refund and settle
 *       a dispute);</li>
 *   <li>{@code payment.events-in}: {@code campaign.activated}, to repair a hold that did not commit.</li>
 * </ul>
 * Since the payment cutover these consumers run in {@code services/payment} only: this configuration is marked
 * {@link ConditionalOnPaymentExecution}, so the monolith in the compose and Kubernetes stacks neither declares these queues
 * nor listens to them (one active consumer per command queue, never two).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnPaymentExecution
public class PaymentMessaging {

    public static final String COMMANDS_QUEUE = "payment.commands";
    public static final String EVENTS_QUEUE = "payment.events-in";

    @Bean
    Declarables paymentCommandsQueue(MessagingTopology topology) {
        return topology.consumerQueue(COMMANDS_QUEUE, Exchanges.COMMANDS, true, "payment.cmd.*");
    }

    @Bean
    Declarables paymentEventsQueue(MessagingTopology topology) {
        return topology.consumerQueue(EVENTS_QUEUE, Exchanges.EVENTS, true, CampaignActivatedV1.TYPE);
    }

    /**
     * Declared here too (EEC-107): the notification service turns payment.escrow-held into the "payment held"
     * notifications, and must not miss a hold published before it first starts.
     */
    @Bean
    Declarables notificationPaymentEventsQueue(MessagingTopology topology) {
        return topology.notificationEventsQueue();
    }

    @Bean
    EventConsumer paymentCommandConsumer(EventConsumer.Factory factory, EscrowCommandService commands,
                                         EscrowSettlementService settlements) {
        return factory.forQueue(COMMANDS_QUEUE, "payment.cmd.*")
                .on(AuthorizeReleaseV1.TYPE, AuthorizeReleaseV1.class,
                        event -> commands.authorizeRelease(event.messageId(), event.payload()))
                .on(FreezeEscrowV1.TYPE, FreezeEscrowV1.class,
                        event -> commands.freezeEscrow(event.messageId(), event.payload()))
                .on(ClosePaymentWindowV1.TYPE, ClosePaymentWindowV1.class,
                        event -> commands.closePaymentWindow(event.messageId(), event.payload()))
                .on(RefundEscrowV1.TYPE, RefundEscrowV1.class,
                        event -> commands.refundEscrow(event.messageId(), event.payload()))
                // EEC-54: the admin's decision on a dispute (saga S8): payment pays the share and refunds the rest.
                .on(SettleDisputeV1.TYPE, SettleDisputeV1.class,
                        event -> settlements.settleDispute(event.messageId(), event.payload()))
                .build();
    }

    @Bean
    EventConsumer paymentEventConsumer(EventConsumer.Factory factory, PaymentService payments) {
        return factory.forQueue(EVENTS_QUEUE, CampaignActivatedV1.TYPE)
                .on(CampaignActivatedV1.TYPE, CampaignActivatedV1.class,
                        event -> payments.repairActivatedCharge(event.payload().chargeTransactionId()))
                .build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "flavors.platform.messaging", name = "consumers-enabled", matchIfMissing = true)
    PaymentQueueListeners paymentQueueListeners(EventConsumer paymentCommandConsumer, EventConsumer paymentEventConsumer) {
        return new PaymentQueueListeners(paymentCommandConsumer, paymentEventConsumer);
    }

    static class PaymentQueueListeners {

        private final EventConsumer commands;
        private final EventConsumer events;

        PaymentQueueListeners(EventConsumer commands, EventConsumer events) {
            this.commands = commands;
            this.events = events;
        }

        @RabbitListener(queues = COMMANDS_QUEUE)
        void onCommand(Message message) {
            commands.dispatch(message);
        }

        @RabbitListener(queues = EVENTS_QUEUE)
        void onEvent(Message message) {
            events.dispatch(message);
        }
    }
}
