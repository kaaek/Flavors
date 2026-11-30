package com.flavors.race;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.service.AdminPaymentMonitoringService;
import com.flavors.dto.CurrentUser;
import com.flavors.enums.Role;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentFacade;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.config.PaymentConfig;
import com.flavors.payment.controller.AdminPayoutController;
import com.flavors.payment.controller.BrandEscrowController;
import com.flavors.payment.controller.BrandPaymentController;
import com.flavors.payment.controller.CreatorEscrowController;
import com.flavors.payment.controller.CreatorPaymentController;
import com.flavors.payment.controller.DemoCheckoutController;
import com.flavors.payment.controller.PaymentCallbackController;
import com.flavors.payment.messaging.PaymentMessaging;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.provider.PaymentProvider;
import com.flavors.payment.service.EscrowCommandService;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.payment.service.EscrowRefundService;
import com.flavors.payment.service.CreatorPaymentReadService;
import com.flavors.payment.service.EscrowSettlementService;
import com.flavors.payment.service.PaymentService;
import com.flavors.payment.service.impl.EscrowPayoutJob;
import com.flavors.payment.service.impl.EscrowRefundJob;
import com.flavors.payment.service.impl.PaymentReconciliationJob;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.testing.ContractCatalog;
import com.flavors.platform.outbox.OutboxRelay;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Declarables;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * EEC-95 payment cutover, the monolith's half: configured as in the compose and Kubernetes stacks
 * ({@code FLAVORS_PAYMENT_EXECUTION_ENABLED=false}) it owns <b>none</b> of the money execution, so the payment service is the
 * only process that does. The counterpart that proves the service owns all of it is {@code PaymentCutoverWiringIT} in
 * {@code services/payment}; the black-box check that the broker shows one consumer per payment queue is
 * {@code deploy/compose/e2e/race_contract_e2e.py} (case X1).
 *
 * <p>What stays is what campaign needs: the read side ({@code PaymentFacade}, {@code PaymentMonitoring}), the outbox relay
 * (the shared table also holds campaign's own commands and events until the databases are split), and campaign's own
 * consumers. Every other test of this module runs with the switch unset (on), which is the single-process monolith.
 */
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.payment.execution.enabled=false", "flavors.whish.mode=demo",
        "flavors.payout.mode=simulated", "flavors.platform.outbox.relay-enabled=true"})
@AutoConfigureMockMvc
class PaymentCutoverBackendIT {

    @Autowired ApplicationContext context;
    @Autowired List<EventConsumer> consumers;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PaymentFacade payments;
    @Autowired PaymentMonitoring monitoring;
    @Autowired AdminPaymentMonitoringService adminMonitoring;

    @Test
    void theMonolithRegistersNoMoneyExecution() {
        for (Class<?> component : new Class<?>[]{
                BrandPaymentController.class, PaymentCallbackController.class, DemoCheckoutController.class,
                AdminPayoutController.class, BrandEscrowController.class, CreatorEscrowController.class,
                PaymentService.class, EscrowPayoutService.class, EscrowRefundService.class,
                EscrowSettlementService.class, EscrowCommandService.class,
                PaymentReconciliationJob.class, EscrowPayoutJob.class, EscrowRefundJob.class,
                PaymentMessaging.class, PaymentConfig.class, PaymentProvider.class, DemoPaymentProvider.class}) {
            assertThat(context.getBeansOfType(component)).as(component.getSimpleName()).isEmpty();
        }
    }

    @Test
    void noMessageOfPaymentIsConsumedHereAndNoPaymentQueueIsDeclaredByTheMonolith() {
        assertThat(consumers).as("campaign's own consumers keep running").isNotEmpty();
        // The counterpart of "every command has exactly one executor" (services/payment): here there is none.
        ContractCatalog.messages().stream().filter(ContractCatalog.Entry::isCommand).forEach(entry ->
                assertThat(consumers.stream().filter(c -> c.accepts(entry.messageType())).count())
                        .as("executors of command %s in the monolith", entry.messageType()).isZero());
        assertThat(consumers).extracting(EventConsumer::queue)
                .doesNotContain("payment.commands", "payment.events-in");
        List<String> queues = context.getBeansOfType(Declarables.class).values().stream()
                .flatMap(d -> d.getDeclarablesByType(Binding.class).stream()).map(Binding::getDestination).toList();
        assertThat(queues).doesNotContain("payment.commands", "payment.events-in");
    }

    @Test
    void theRelayStaysBecauseTheSharedOutboxAlsoHoldsCampaignsOwnCommandsAndEvents() {
        assertThat(context.getBeansOfType(OutboxRelay.class)).hasSize(1);
    }

    @Test
    void theMoneyRoutesAreNotServedByTheMonolithAnyMore() throws Exception {
        var brand = login(1L, Role.BRAND);
        var creator = login(2L, Role.CREATOR);
        var admin = login(3L, Role.ADMIN, "ROLE_ADMIN_MFA");
        mvc.perform(post("/api/brand/campaigns/1/payment").header("Idempotency-Key", "k").with(csrf()).with(brand))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/brand/campaigns/1/escrow").with(brand)).andExpect(status().isNotFound());
        mvc.perform(get("/api/creator/campaigns/1/escrow").with(creator)).andExpect(status().isNotFound());
        mvc.perform(post("/api/admin/payouts/1/review-evidence").with(csrf()).with(admin)
                .contentType("application/json").content("{\"evidenceReference\":\"r\",\"finding\":\"f\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/public/payments/callback").param("externalId", "demo:x")).andExpect(status().isNotFound());
        mvc.perform(get("/api/public/payments/return").param("externalId", "demo:x")).andExpect(status().isNotFound());
        mvc.perform(get("/api/public/payments/demo").param("externalId", "demo:x")).andExpect(status().isNotFound());
    }

    @Test
    void campaignKeepsItsReadsOfPaymentThroughTheFacadeAndTheMonitoringView() {
        long[] ids = campaignOfNewCreator();
        long campaign = ids[1];
        assertThat(payments.escrowStatus(campaign)).isEmpty();
        jdbc.update("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 20003, 'DEMO', 'HELD', now())", campaign, ids[0]);
        assertThat(payments.escrowStatus(campaign)).contains(EscrowStatus.HELD);
        assertThat(payments.payoutStatus(campaign)).isEmpty();
        assertThat(monitoring).isNotNull();
        assertThat(adminMonitoring).isNotNull();
    }

    /**
     * EEC-53: the creator's payment tracking reads campaign data in-process ({@code CreatorPaymentCampaigns}), so it is served
     * by the monolith whatever the switch says, once, and the gateway and the Ingress route it to campaign. The payment
     * service does not have it ({@code PaymentCutoverWiringIT}).
     */
    @Test
    void theCreatorPaymentTrackingStaysInTheMonolithEvenWithPaymentExecutionOff() throws Exception {
        assertThat(context.getBeansOfType(CreatorPaymentController.class)).hasSize(1);
        assertThat(context.getBeansOfType(CreatorPaymentReadService.class)).hasSize(1);
        long[] ids = campaignOfNewCreator();
        jdbc.update("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 20003, 'DEMO', 'HELD', now())", ids[1], ids[0]);
        mvc.perform(get("/api/creator/payments/" + ids[1]).with(login(ids[0], Role.CREATOR)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.campaignId").value(ids[1]));
        mvc.perform(get("/api/creator/payments").with(login(ids[0], Role.CREATOR))).andExpect(status().isOk());
    }

    /** A creator and one of their campaigns, as {@code {creatorId, campaignId}}. */
    private long[] campaignOfNewCreator() {
        long brand = jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES "
                + "(concat(gen_random_uuid(), '@example.test'), 'x', 'BRAND') RETURNING id", Long.class);
        long creator = jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES "
                + "(concat(gen_random_uuid(), '@example.test'), 'x', 'CREATOR') RETURNING id", Long.class);
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'B', 'M', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'C', 'Food', 'Beirut', 0, 0)", creator);
        long campaign = jdbc.queryForObject("INSERT INTO campaign (brand_id, creator_id, name, status, "
                + "price_offered_cents, agreed_price_cents, start_date, last_posting_date) VALUES (?, ?, 'Read', "
                + "'ACTIVE', 20003, 20003, current_date, current_date) RETURNING id", Long.class, brand, creator);
        return new long[]{creator, campaign};
    }

    private static RequestPostProcessor login(long id, Role role, String... extraAuthorities) {
        var authorities = new ArrayList<GrantedAuthority>();
        authorities.add(new SimpleGrantedAuthority(role.authority()));
        for (String authority : extraAuthorities) {
            authorities.add(new SimpleGrantedAuthority(authority));
        }
        return authentication(UsernamePasswordAuthenticationToken.authenticated(
                new CurrentUser(id, role.name().toLowerCase() + "@example.test", role, null, true), null, authorities));
    }
}
