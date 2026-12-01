package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.api.ActivationResult;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.campaign.service.PaymentWindowService;
import com.flavors.payment.dto.PaymentResult;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.provider.ProviderPaymentStatus;
import com.flavors.payment.provider.SimulatedPaymentProvider;
import com.flavors.payment.service.PaymentService;
import com.flavors.platform.messaging.testing.InProcessBus;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Saga S1, pay (EEC-95 P2b): payment asks campaign to activate a paid charge and campaign decides under its own lock;
 * payment holds the escrow or records the money as received but not held. Design tests T1, T2, T3, T4, T5, T6, T7 and T8,
 * with campaign's real {@code activate}, payment's real service and the outbox. Campaign can be switched off for a call
 * ("campaign is down") with {@link FlakyCampaign}. T1, T4, T6 and T8 assert the durable refused-charge return.
 */
@Import({TestcontainersConfiguration.class, PaymentSagaIT.FlakyCampaign.class})
@SpringBootTest
class PaymentSagaIT {

    private static final long AGREED = 65_000L;

    /** Wraps the real campaign facade so a test can make its activation call fail like an unreachable service. */
    @TestConfiguration(proxyBeanMethods = false)
    static class FlakyCampaign {

        static final AtomicBoolean DOWN = new AtomicBoolean();
        static final List<String> ACTIVATIONS = new ArrayList<>();

        @Bean
        @Primary
        CampaignFacade flakyCampaignFacade(@Qualifier("campaignFacadeImpl") CampaignFacade real) {
            return (CampaignFacade) Proxy.newProxyInstance(CampaignFacade.class.getClassLoader(),
                    new Class<?>[] {CampaignFacade.class}, (proxy, method, args) -> {
                        if (method.getName().equals("activate")) {
                            synchronized (ACTIVATIONS) {
                                ACTIVATIONS.add(String.valueOf(args[0]) + ":" + args[1]);
                            }
                            if (DOWN.get()) {
                                throw new CampaignUnavailableException("campaign is down (test)", null);
                            }
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    @Autowired PaymentService payments;
    @Autowired PaymentWindowService paymentWindows;
    @Autowired SimulatedPaymentProvider simulated;
    @Autowired InProcessBus bus;
    @Autowired JdbcTemplate jdbc;
    @Autowired @Qualifier("campaignFacadeImpl") CampaignFacade campaignFacade;

    @BeforeEach
    void settle() {
        FlakyCampaign.DOWN.set(false);
        bus.reset();
        bus.drain(); // messages left behind by other tests must not leak into this one
    }

    @Test // T1, T8: a charge paid after the window closed (or after a cancel) is refused and not held
    void aChargePaidAfterTheCampaignMovedOnIsRefusedAndRecordedNotHeld() {
        for (String reason : List.of("EXPIRED", "CANCELLED")) {
            Fixture f = fixture();
            String reference = start(f);
            if (reason.equals("EXPIRED")) {
                jdbc.update("UPDATE campaign SET payment_deadline = now() - interval '1 minute' WHERE id = ?", f.campaign());
                paymentWindows.expireOverduePayments();
            } else {
                jdbc.update("UPDATE campaign SET status = 'CANCELLED' WHERE id = ?", f.campaign());
            }
            simulated.setOutcome(reference, ProviderPaymentStatus.PAID);

            PaymentResult result = payments.reconcile(reference).orElseThrow();

            assertThat(result.status()).isEqualTo(PaymentTransactionStatus.SUCCEEDED);
            assertThat(result.held()).isFalse();
            assertThat(status(f)).isEqualTo(reason);
            assertThat(escrow(f)).isEqualTo("PENDING");
            assertThat(chargeOutcome(reference)).isEqualTo("REFUSED:NOT_AWAITING_PAYMENT");
            assertNotHeldReturn(reference);
            assertThat(audits("PAYMENT_NOT_HELD", f)).isEqualTo(1);
            // The event that drives the admin view and the "it will be returned" notice.
            assertThat(events("payment.charge-received-not-held", f)).isEqualTo(1);
            assertThat(events("payment.escrow-held", f)).isZero();
            assertThat(events("campaign.activated", f)).isZero();
        }
    }

    @Test // T2: activation commits first, so Timer B then leaves the campaign alone
    void aChargeActivatedBeforeTheDeadlineIsNotUndoneByTimerB() {
        Fixture f = fixture();
        String reference = start(f);
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        payments.reconcile(reference);
        jdbc.update("UPDATE campaign SET payment_deadline = now() - interval '1 minute' WHERE id = ?", f.campaign());

        paymentWindows.expireOverduePayments();
        bus.drain();

        assertThat(status(f)).isEqualTo("ACTIVE");
        assertThat(escrow(f)).isEqualTo("HELD");
        assertThat(events("payment.cmd.close-payment-window", f)).isZero();
    }

    @Test // T3: eight concurrent confirmations hold once
    void eightConcurrentConfirmationsOfOneChargeHoldOnceWithOneEventAndTwoNotifications() throws Exception {
        Fixture f = fixture();
        String reference = start(f);
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Object>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(CompletableFuture.supplyAsync(() -> {
                await(start);
                return payments.reconcile(reference);
            }));
        }
        start.countDown();
        for (var call : calls) {
            call.get(30, TimeUnit.SECONDS);
        }
        bus.drain();

        assertThat(status(f)).isEqualTo("ACTIVE");
        assertThat(escrow(f)).isEqualTo("HELD");
        assertThat(audits("ESCROW_HELD", f)).isEqualTo(1);
        assertThat(audits("CAMPAIGN_ACTIVATED", f)).isEqualTo(1);
        assertThat(events("payment.escrow-held", f)).isEqualTo(1);
        assertThat(events("campaign.activated", f)).isEqualTo(1);
        // EEC-107: the notification service writes the two notifications from payment.escrow-held, not payment.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification WHERE campaign_id = ? AND type = 'ESCROW_HELD'",
                Integer.class, f.campaign())).isZero();
        assertThat(chargeOutcome(reference)).isEqualTo("ACTIVATED:");
    }

    @Test // T4: two charges both paid: the first is held, the second is refused
    void aSecondPaidChargeForTheSameCampaignIsRefusedAsAnotherChargeActivatedIt() {
        Fixture f = fixture();
        String first = start(f);
        // A second attempt (the first one's checkout was abandoned, then paid anyway).
        long escrowId = jdbc.queryForObject("SELECT id FROM escrow_payment WHERE campaign_id = ?", Long.class, f.campaign());
        String second = "second-" + UUID.randomUUID();
        jdbc.update("INSERT INTO payment_transaction (escrow_id, type, status, amount_cents, provider_ref) "
                + "VALUES (?, 'CHARGE', 'PENDING', ?, ?)", escrowId, AGREED, second);
        simulated.setOutcome(first, ProviderPaymentStatus.PAID);
        simulated.setOutcome(second, ProviderPaymentStatus.PAID);

        payments.reconcile(first);
        payments.reconcile(second);
        bus.drain();

        assertThat(escrow(f)).isEqualTo("HELD");
        assertThat(chargeOutcome(first)).isEqualTo("ACTIVATED:");
        assertThat(chargeOutcome(second)).isEqualTo("REFUSED:OTHER_CHARGE_ACTIVATED");
        assertNotHeldReturn(second);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM escrow_refund_operation r JOIN payment_transaction t
                ON t.id = r.charge_transaction_id WHERE t.provider_ref = ?
                """, Integer.class, first)).isZero();
        assertThat(audits("PAYMENT_NOT_HELD", f)).isEqualTo(1);
        assertThat(events("payment.charge-received-not-held", f)).isEqualTo(1);
        assertThat(events("campaign.activated", f)).isEqualTo(1);
    }

    @Test // T5: campaign activated, payment never recorded the hold
    void anActivationWhosePaymentHalfNeverCommittedIsRepairedByTheCampaignActivatedEvent() {
        Fixture f = fixture();
        String reference = start(f);
        long charge = jdbc.queryForObject("SELECT id FROM payment_transaction WHERE provider_ref = ?", Long.class, reference);
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        // Campaign decided (ACTIVE, with its event), then payment "crashed" before it recorded anything.
        ActivationResult activation = campaignFacade.activate(f.campaign(), charge, AGREED);
        assertThat(activation.outcome()).isEqualTo(ActivationResult.Outcome.ACTIVATED);
        assertThat(escrow(f)).isEqualTo("PENDING");
        assertThat(chargeOutcome(reference)).isEqualTo(":");

        bus.drain(); // campaign.activated reaches payment, which holds for that charge

        assertThat(escrow(f)).isEqualTo("HELD");
        assertThat(chargeOutcome(reference)).isEqualTo("ACTIVATED:");
        assertThat(audits("ESCROW_HELD", f)).isEqualTo(1);
        assertThat(audits("ESCROW_HOLD_REPAIRED", f)).isEqualTo(1);

        // The callback, the return and the sweep arrive later: the charge is decided, so nothing is asked twice.
        payments.reconcile(reference);
        payments.reconcileOpenPayments(Duration.ZERO);
        bus.drain();
        assertThat(audits("CAMPAIGN_ACTIVATED", f)).isEqualTo(1);
        assertThat(audits("ESCROW_HELD", f)).isEqualTo(1);
        assertThat(events("campaign.activated", f)).isEqualTo(1);
    }

    @Test // T6: the payability answer was stale, activation decides
    void aPayabilityReadThatSaidYesDoesNotMakeALateChargeHeld() {
        Fixture f = fixture();
        String reference = start(f); // campaign said "payable" when the Pay click opened the checkout
        jdbc.update("UPDATE campaign SET payment_deadline = now() - interval '1 minute' WHERE id = ?", f.campaign());
        paymentWindows.expireOverduePayments();
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);

        PaymentResult result = payments.reconcile(reference).orElseThrow();

        assertThat(result.held()).isFalse();
        assertThat(status(f)).isEqualTo("EXPIRED");
        assertThat(escrow(f)).isEqualTo("PENDING");
        assertThat(chargeOutcome(reference)).isEqualTo("REFUSED:NOT_AWAITING_PAYMENT");
        assertNotHeldReturn(reference);
    }

    private void assertNotHeldReturn(String reference) {
        assertThat(jdbc.queryForMap("""
                SELECT r.reason, r.status, r.amount_cents FROM escrow_refund_operation r
                JOIN payment_transaction t ON t.id = r.charge_transaction_id WHERE t.provider_ref = ?
                """, reference)).containsEntry("reason", "NOT_HELD_RETURN")
                .containsEntry("status", "AUTHORIZED").containsEntry("amount_cents", AGREED);
    }

    @Test // T7: campaign down while the paid callback arrives
    void campaignDownDuringThePaidCallbackLeavesTheChargeUnmarkedAndTheSweepActivatesItLater() {
        Fixture f = fixture();
        String reference = start(f);
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        FlakyCampaign.DOWN.set(true);

        PaymentResult result = payments.reconcile(reference).orElseThrow(); // the callback still answers 200

        assertThat(result.status()).isEqualTo(PaymentTransactionStatus.PENDING);
        assertThat(result.held()).isFalse();
        assertThat(chargeOutcome(reference)).isEqualTo(":");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_transaction WHERE provider_ref = ?", String.class,
                reference)).isEqualTo("PENDING");
        assertThat(status(f)).isEqualTo("AWAITING_PAYMENT");

        FlakyCampaign.DOWN.set(false);
        assertThat(payments.reconcileOpenPayments(Duration.ZERO)).isGreaterThanOrEqualTo(1);
        bus.drain();

        assertThat(status(f)).isEqualTo("ACTIVE");
        assertThat(escrow(f)).isEqualTo("HELD");
        assertThat(chargeOutcome(reference)).isEqualTo("ACTIVATED:");
    }

    @Test // T7, after the deadline: campaign stays down past it, Timer B expires first, the sweep then gets a refusal
    void campaignDownPastTheDeadlineExpiresFirstAndTheLateChargeIsRefused() {
        Fixture f = fixture();
        String reference = start(f);
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        FlakyCampaign.DOWN.set(true);
        payments.reconcile(reference);
        jdbc.update("UPDATE campaign SET payment_deadline = now() - interval '1 minute' WHERE id = ?", f.campaign());
        paymentWindows.expireOverduePayments(); // Timer B runs in campaign itself, not through the facade

        FlakyCampaign.DOWN.set(false);
        payments.reconcileOpenPayments(Duration.ZERO);
        payments.reconcile(reference);
        bus.drain();

        assertThat(status(f)).isEqualTo("EXPIRED");
        assertThat(escrow(f)).isEqualTo("PENDING");
        assertThat(audits("PAYMENT_NOT_HELD", f)).isEqualTo(1);
    }

    private String start(Fixture f) {
        payments.startPayment(f.brand(), f.campaign(), UUID.randomUUID().toString());
        return jdbc.queryForObject("""
                SELECT t.provider_ref FROM payment_transaction t JOIN escrow_payment e ON t.escrow_id = e.id
                WHERE e.campaign_id = ? ORDER BY t.id LIMIT 1
                """, String.class, f.campaign());
    }

    private String status(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign());
    }

    private String escrow(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM escrow_payment WHERE campaign_id = ?", String.class, f.campaign());
    }

    /** "ACTIVATED:" or "REFUSED:REASON", or ":" while campaign has not been asked (or has not answered). */
    private String chargeOutcome(String reference) {
        return jdbc.queryForObject("SELECT coalesce(activation_outcome, '') || ':' || coalesce(activation_refused_reason, '') "
                + "FROM payment_transaction WHERE provider_ref = ?", String.class, reference);
    }

    private int audits(String action, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_id = ? "
                + "AND entity_type IN ('campaign', 'escrow_payment')", Integer.class, action, f.campaign());
    }

    private int events(String type, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                Integer.class, type, Long.toString(f.campaign()));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test synchronization timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Fixture fixture() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'K', '70000000')",
                brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Lara', 'Burgers', 'Beirut', 1000, 5000)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Saga S1', 'AWAITING_PAYMENT', 50000, ?, current_date + 1, current_date + 10,
                        now() - interval '2 days', now() - interval '1 day', now() + interval '2 days')
                RETURNING id
                """, Long.class, brand, creator, AGREED);
        return new Fixture(brand, campaign);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long campaign) {
    }
}
