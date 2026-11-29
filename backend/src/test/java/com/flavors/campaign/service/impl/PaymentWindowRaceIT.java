package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.service.PaymentWindowService;
import com.flavors.payment.provider.ProviderPaymentStatus;
import com.flavors.payment.provider.SimulatedPaymentProvider;
import com.flavors.payment.service.PaymentService;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.repository.NotificationRepository;
import com.flavors.service.AuditLogger;
import com.flavors.support.LockChoreography;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * EEC-95 P2c, races on the payment window (design R1, R19, R20; tests T1, T2, T6 and T22 for Timer B).
 *
 * <p>The monolith decided "hold and activate" against "expire" with one row lock on {@code campaign}. After the split
 * the same two decisions are still taken under that lock, now by two different callers (payment's activation call and
 * campaign's own Timer B). These tests put both callers in the lock's queue in a chosen order, with
 * {@link LockChoreography} (no sleeps, no scheduler), and check that exactly the first in line wins and that every other
 * effect follows from that winner alone: the campaign status, the escrow, the charge's recorded outcome, the audit rows
 * and the messages.
 *
 * <p>Timer B runs here with a clock a day past the deadline while the activation keeps the real one, which is the
 * boundary the lock has to resolve: both callers are "right" at their own instant.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.payment.deadline-expiration-cron=-"})
class PaymentWindowRaceIT {

    @Autowired PaymentService payments;
    @Autowired PaymentWindowService realTimerB;
    @Autowired SimulatedPaymentProvider simulated;
    @Autowired InProcessBus bus;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired CampaignRepository campaigns;
    @Autowired CampaignOutbox outbox;
    @Autowired NotificationRepository notifications;
    @Autowired AuditLogger audit;
    @Autowired TransactionOperations txOps;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    /** Timer B as it would run just after the deadline, while the payer's callback is processed "now". */
    private PaymentWindowService timerBAfterTheDeadline() {
        Clock late = Clock.fixed(Instant.now().plus(Duration.ofDays(3)), ZoneOffset.UTC);
        return new PaymentWindowServiceImpl(campaigns, outbox, notifications, audit, txOps, late);
    }

    @ParameterizedTest(name = "{0} is first in the lock queue")
    @ValueSource(strings = {"ACTIVATION", "TIMER_B"})
    void exactlyOneOfActivationAndTimerBWinsAndTheOtherSeesTheWinnersState(String first) throws Exception {
        Fixture f = fixture();
        String reference = start(f);
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        PaymentWindowService timerB = timerBAfterTheDeadline();

        Future<?> activation;
        Future<Integer> expiry;
        try (LockChoreography race = new LockChoreography(jdbc, tx, "campaign", f.campaign())) {
            if (first.equals("ACTIVATION")) {
                activation = race.queue(() -> payments.reconcile(reference));
                expiry = race.queue(timerB::expireOverduePayments);
            } else {
                expiry = race.queue(timerB::expireOverduePayments);
                activation = race.queue(() -> payments.reconcile(reference));
            }
            race.open();
            activation.get(30, TimeUnit.SECONDS);
            expiry.get(30, TimeUnit.SECONDS);
        }
        bus.drain();

        if (first.equals("ACTIVATION")) {
            // Activation committed first: the money is held and Timer B finds nothing to expire.
            assertThat(status(f)).isEqualTo("ACTIVE");
            assertThat(escrow(f)).isEqualTo("HELD");
            assertThat(chargeOutcome(reference)).isEqualTo("ACTIVATED:");
            assertThat(expiry.get()).isZero();
            assertThat(audits("CAMPAIGN_ACTIVATED", f)).isEqualTo(1);
            assertThat(audits("PAYMENT_WINDOW_EXPIRED", f)).isZero();
            assertThat(audits("PAYMENT_NOT_HELD", f)).isZero();
            assertThat(messages("payment.cmd.close-payment-window", f)).isZero();
            assertThat(messages("payment.escrow-held", f)).isEqualTo(1);
            assertThat(messages("payment.charge-received-not-held", f)).isZero();
        } else {
            // Timer B committed first: the campaign is expired and the late charge is recorded as received, not held.
            assertThat(status(f)).isEqualTo("EXPIRED");
            assertThat(escrow(f)).isEqualTo("PENDING");
            assertThat(chargeOutcome(reference)).isEqualTo("REFUSED:NOT_AWAITING_PAYMENT");
            assertThat(expiry.get()).isEqualTo(1);
            assertThat(audits("CAMPAIGN_ACTIVATED", f)).isZero();
            assertThat(audits("PAYMENT_WINDOW_EXPIRED", f)).isEqualTo(1);
            assertThat(audits("PAYMENT_NOT_HELD", f)).isEqualTo(1);
            assertThat(messages("payment.cmd.close-payment-window", f)).isEqualTo(1);
            assertThat(messages("payment.escrow-held", f)).isZero();
            assertThat(messages("payment.charge-received-not-held", f)).isEqualTo(1);
        }
        // Whoever won, the loser left nothing half-done.
        assertThat(messages("campaign.activated", f)).isEqualTo(first.equals("ACTIVATION") ? 1 : 0);
        assertThat(bus.deadLetters()).isEmpty();
    }

    @Test // T22 for Timer B: two campaign replicas fire the same tick, one effect per campaign
    void twoTimerBRunnersExpireACampaignOnceWithOneCommandOneAuditAndTwoNotifications() throws Exception {
        Fixture f = fixture();
        start(f); // an open attempt, so the close command has something to close
        jdbc.update("UPDATE campaign SET payment_deadline = now() - interval '1 minute' WHERE id = ?", f.campaign());

        Future<Integer> first;
        Future<Integer> second;
        try (LockChoreography race = new LockChoreography(jdbc, tx, "campaign", f.campaign())) {
            // Both runners have read the candidate list (the campaign is overdue) before either takes the row lock.
            first = race.queue(realTimerB::expireOverduePayments);
            second = race.queue(realTimerB::expireOverduePayments);
            race.open();
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        }
        bus.drain();

        assertThat(first.get() + second.get()).isEqualTo(1);
        assertThat(status(f)).isEqualTo("EXPIRED");
        assertThat(audits("PAYMENT_WINDOW_EXPIRED", f)).isEqualTo(1);
        assertThat(messages("payment.cmd.close-payment-window", f)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification WHERE campaign_id = ? "
                + "AND type = 'CAMPAIGN_PAYMENT_EXPIRED'", Integer.class, f.campaign())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign()))
                .isEqualTo(1L); // one status change, one version bump
        // Payment closed its unfinished attempt once and then ignored the (identical) command.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_transaction t JOIN escrow_payment e "
                + "ON t.escrow_id = e.id WHERE e.campaign_id = ? AND t.status = 'FAILED'", Integer.class, f.campaign()))
                .isEqualTo(1);
    }

    @Test // R5/T8 under contention: a late "paid" for a campaign that Timer B is expiring right now
    void aLateChargeQueuedBehindTimerBIsRefusedAndTheEscrowStaysPendingForTheReturn() throws Exception {
        Fixture f = fixture();
        String reference = start(f);
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        jdbc.update("UPDATE campaign SET payment_deadline = now() - interval '1 minute' WHERE id = ?", f.campaign());

        Future<?> activation;
        Future<Integer> expiry;
        try (LockChoreography race = new LockChoreography(jdbc, tx, "campaign", f.campaign())) {
            expiry = race.queue(realTimerB::expireOverduePayments);
            activation = race.queue(() -> payments.reconcile(reference));
            race.open();
            expiry.get(30, TimeUnit.SECONDS);
            activation.get(30, TimeUnit.SECONDS);
        }
        bus.drain();

        assertThat(status(f)).isEqualTo("EXPIRED");
        assertThat(escrow(f)).isEqualTo("PENDING");
        assertThat(chargeOutcome(reference)).isEqualTo("REFUSED:NOT_AWAITING_PAYMENT");
        // The closing command arrives at payment after the charge was already answered: it changes nothing.
        assertThat(jdbc.queryForObject("SELECT status FROM payment_transaction WHERE provider_ref = ?", String.class,
                reference)).isEqualTo("SUCCEEDED");
    }

    @Test // T1/T6/T8 with the close command already applied: the money arrives after payment closed the attempt
    void aChargePaidAfterPaymentClosedTheAttemptIsStillRecordedAsReceivedAndNotHeld() {
        Fixture f = fixture();
        String reference = start(f);
        jdbc.update("UPDATE campaign SET payment_deadline = now() - interval '1 minute' WHERE id = ?", f.campaign());
        realTimerB.expireOverduePayments();
        bus.drain(); // payment executes ClosePaymentWindow: the open attempt is marked FAILED
        assertThat(jdbc.queryForObject("SELECT status FROM payment_transaction WHERE provider_ref = ?", String.class,
                reference)).isEqualTo("FAILED");

        // The payer had already paid at the provider; the callback only now arrives.
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        payments.reconcile(reference);
        payments.reconcile(reference); // and a repeat of it
        bus.drain();

        assertThat(status(f)).isEqualTo("EXPIRED");
        assertThat(escrow(f)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_transaction WHERE provider_ref = ?", String.class,
                reference)).as("money was received, so the charge is not left as FAILED").isEqualTo("SUCCEEDED");
        assertThat(chargeOutcome(reference)).isEqualTo("REFUSED:NOT_AWAITING_PAYMENT");
        assertThat(audits("PAYMENT_NOT_HELD", f)).isEqualTo(1);
        assertThat(messages("payment.charge-received-not-held", f)).isEqualTo(1);
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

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

    private String chargeOutcome(String reference) {
        return jdbc.queryForObject("SELECT coalesce(activation_outcome, '') || ':' || coalesce(activation_refused_reason, '') "
                + "FROM payment_transaction WHERE provider_ref = ?", String.class, reference);
    }

    private int audits(String action, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_id = ? "
                + "AND entity_type IN ('campaign', 'escrow_payment')", Integer.class, action, f.campaign());
    }

    private int messages(String type, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                Integer.class, type, Long.toString(f.campaign()));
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
                VALUES (?, ?, 'Window race', 'AWAITING_PAYMENT', 50000, 65000, current_date + 1, current_date + 10,
                        now() - interval '2 days', now() - interval '1 day', now() + interval '2 days')
                RETURNING id
                """, Long.class, brand, creator);
        return new Fixture(brand, campaign);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long campaign) {
    }
}
