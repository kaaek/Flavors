package com.flavors.payment.staging;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.contracts.Exchanges;
import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.contracts.commands.v1.ClosePaymentWindowV1;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.commands.v1.SettleDisputeV1;
import com.flavors.contracts.events.v1.CampaignActivatedV1;
import com.flavors.payment.controller.AdminPayoutController;
import com.flavors.payment.controller.BrandEscrowController;
import com.flavors.payment.controller.BrandPaymentController;
import com.flavors.payment.controller.CreatorEscrowController;
import com.flavors.payment.controller.DemoCheckoutController;
import com.flavors.payment.controller.PaymentCallbackController;
import com.flavors.payment.messaging.PaymentMessaging;
import com.flavors.payment.provider.PaymentProvider;
import com.flavors.payment.provider.PayoutProvider;
import com.flavors.payment.service.EscrowCommandService;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.payment.service.EscrowRefundService;
import com.flavors.payment.service.EscrowSettlementService;
import com.flavors.payment.service.PaymentService;
import com.flavors.payment.service.impl.EscrowPayoutJob;
import com.flavors.payment.service.impl.EscrowRefundJob;
import com.flavors.payment.service.impl.PaymentReconciliationJob;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.RoutingKeys;
import com.flavors.platform.messaging.testing.ContractCatalog;
import com.flavors.platform.messaging.testing.ContractCatalog.Entry;
import com.flavors.platform.outbox.OutboxRelay;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Declarables;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.util.ClassUtils;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.flavors.campaign.api.CampaignFacade;

/**
 * EEC-95 payment cutover: the payment service owns every money action, and exactly one process executes each command.
 *
 * <p>The first test lists what moved here from the monolith (routes, jobs, command handlers, consumers, relay). The
 * others are {@code ContractWiringIT} (backend) as it now applies to the process that executes the commands: every
 * message a consumer handles is bound to its queue on the exchange it is published to, a queue gets only what its consumer
 * handles, and <b>every command has exactly one executor</b>. The monolith's counterpart, {@code PaymentCutoverBackendIT},
 * proves the monolith, configured as in the compose and Kubernetes stacks, has none. Together they say one process.
 */
@SpringBootTest(properties = {"flavors.whish.mode=demo", "flavors.platform.outbox.relay-enabled=true"})
@Import(PaymentStagingIT.Database.class)
class PaymentCutoverWiringIT {

    @Autowired ApplicationContext context;
    @Autowired List<EventConsumer> consumers;
    @MockitoBean CampaignFacade campaigns;

    @Test
    void theServiceRunsEverythingTheMonolithRanForMoney() {
        for (Class<?> component : new Class<?>[]{
                // routes
                BrandPaymentController.class, PaymentCallbackController.class, DemoCheckoutController.class,
                AdminPayoutController.class, BrandEscrowController.class, CreatorEscrowController.class,
                // the money logic and its command handlers
                PaymentService.class, EscrowPayoutService.class, EscrowRefundService.class,
                EscrowSettlementService.class, EscrowCommandService.class,
                // jobs: reconciliation, payouts, the dispute refund job
                PaymentReconciliationJob.class, EscrowPayoutJob.class, EscrowRefundJob.class,
                // the queues and their consumers, and the relay for what payment writes
                PaymentMessaging.class, OutboxRelay.class,
                PaymentProvider.class, PayoutProvider.class}) {
            assertThat(context.getBeansOfType(component)).as(component.getSimpleName()).hasSize(1);
        }
        assertThat(consumers).extracting(EventConsumer::queue)
                .containsExactlyInAnyOrder(PaymentMessaging.COMMANDS_QUEUE, PaymentMessaging.EVENTS_QUEUE);
    }

    @Test
    void theCreatorPaymentTrackingIsNotHereBecauseItReadsCampaignDataInProcess() {
        // EEC-53: served by the monolith (gateway and Ingress route /api/creator/payments to campaign) until P3.
        assertThat(ClassUtils.isPresent("com.flavors.payment.controller.CreatorPaymentController", context.getClassLoader())).isFalse();
        assertThat(ClassUtils.isPresent("com.flavors.payment.service.CreatorPaymentReadService", context.getClassLoader())).isFalse();
    }

    @Test
    void thePaymentConsumersHandleExactlyTheCommandsAndEventsPaymentHears() {
        EventConsumer commands = consumers.stream().filter(c -> c.queue().equals(PaymentMessaging.COMMANDS_QUEUE))
                .findFirst().orElseThrow();
        EventConsumer events = consumers.stream().filter(c -> c.queue().equals(PaymentMessaging.EVENTS_QUEUE))
                .findFirst().orElseThrow();
        for (String type : List.of(AuthorizeReleaseV1.TYPE, FreezeEscrowV1.TYPE, ClosePaymentWindowV1.TYPE,
                RefundEscrowV1.TYPE, SettleDisputeV1.TYPE)) {
            assertThat(commands.accepts(type)).as(type).isTrue();
        }
        assertThat(events.accepts(CampaignActivatedV1.TYPE)).isTrue();
    }

    // ---- ContractWiringIT, for the process that executes payment ------------------------------------------------------

    private List<Binding> bindings() {
        List<Binding> all = new ArrayList<>();
        context.getBeansOfType(Declarables.class).values()
                .forEach(d -> all.addAll(d.getDeclarablesByType(Binding.class)));
        return all;
    }

    @Test
    void everyMessageAConsumerHandlesIsBoundToItsQueueOnTheExchangeItIsPublishedTo() {
        List<Binding> bindings = bindings();
        assertThat(consumers).isNotEmpty();
        for (EventConsumer consumer : consumers) {
            for (Entry entry : ContractCatalog.messages()) {
                if (!consumer.accepts(entry.messageType())) {
                    continue;
                }
                assertThat(bindings).as("%s is handled by the consumer of %s but nothing routes it there",
                                entry.messageType(), consumer.queue())
                        .anySatisfy(b -> {
                            assertThat(b.getDestination()).isEqualTo(consumer.queue());
                            assertThat(b.getExchange()).isEqualTo(Exchanges.forType(entry.messageType()));
                            assertThat(RoutingKeys.matches(b.getRoutingKey(), entry.messageType())).isTrue();
                        });
            }
        }
    }

    @Test
    void aQueueOnlyReceivesMessagesItsConsumerHandles() {
        for (EventConsumer consumer : consumers) {
            for (Binding binding : bindings()) {
                if (!binding.getDestination().equals(consumer.queue())) {
                    continue;
                }
                for (Entry entry : ContractCatalog.messages()) {
                    boolean routed = binding.getExchange().equals(Exchanges.forType(entry.messageType()))
                            && RoutingKeys.matches(binding.getRoutingKey(), entry.messageType());
                    if (routed) {
                        assertThat(consumer.accepts(entry.messageType()))
                                .as("%s is routed to %s by %s but its consumer has no handler for it: it would be "
                                        + "retried and dead-lettered", entry.messageType(), consumer.queue(),
                                        binding.getRoutingKey())
                                .isTrue();
                    }
                }
            }
        }
    }

    @Test
    void everyCommandHasExactlyOneExecutor() {
        for (Entry entry : ContractCatalog.messages()) {
            if (!entry.isCommand()) {
                continue;
            }
            long executors = consumers.stream().filter(c -> c.accepts(entry.messageType())).count();
            assertThat(executors).as("executors of command " + entry.messageType()).isEqualTo(1);
        }
    }

    @Test
    void theCommandsAreOnTheirOwnOrderedQueueAndEventsAreNot() {
        // A command queue is read by one consumer at a time (FIFO per campaign); this is what the version gate relies on.
        for (Binding binding : bindings()) {
            if (binding.getRoutingKey().startsWith("payment.cmd.")) {
                assertThat(binding.getExchange()).isEqualTo(Exchanges.COMMANDS);
            }
            if (binding.getExchange().equals(Exchanges.COMMANDS)) {
                assertThat(binding.getRoutingKey()).contains(".cmd.");
            }
        }
    }
}
