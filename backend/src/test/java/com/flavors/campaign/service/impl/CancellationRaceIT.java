package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.dto.CancelCampaignResponse;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.mapper.ProofReviewMapper;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.ProofReviewRepository;
import com.flavors.campaign.service.CampaignCancellationService;
import com.flavors.campaign.service.CampaignCancellationService.Side;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.exception.CampaignCancellationException;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.payment.provider.ProviderPaymentStatus;
import com.flavors.payment.provider.SimulatedPaymentProvider;
import com.flavors.payment.service.PaymentService;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.proof.api.ProofFacade;
import com.flavors.service.AuditLogger;
import com.flavors.support.LockChoreography;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * EEC-95 race tests with the cancel halves EEC-55 makes testable (docs/EEC-95-race-tests.md: T8, T10 and T11).
 *
 * <p>Cancel decides under the same campaign row lock as activation (a payment), approval, rejection and Timer C, so for
 * every order they queue in, the first in line wins and the others see its state. The tests put the competitors in the
 * lock's queue with {@link LockChoreography} (no sleeps) and check that every effect follows the winner alone.
 *
 * <ul>
 *   <li><b>T8, cancel vs a late payment</b>: cancel first, the late charge is refused and not held; payment first, the
 *       campaign is active and the cancel that follows is a full refund.</li>
 *   <li><b>T10, cancel vs approval or Timer C</b>: one of them wins in both orders. The release first: it is authorized
 *       exactly once and the cancel is refused. The cancel first: work started with the proof, so it opens the dispute
 *       (EEC-54), nothing is authorized and the payment freezes.</li>
 *   <li><b>T11, cancel after release authorization</b>: refused, no command, whoever authorized.</li>
 * </ul>
 *
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.payment.deadline-expiration-cron=-", "flavors.escrow.release-deadline-cron=-"})
class CancellationRaceIT {

    @Autowired CampaignCancellationService cancellations;
    @Autowired PaymentService payments;
    @Autowired SimulatedPaymentProvider simulated;
    @Autowired ProofReviewService reviews;
    @Autowired CampaignRepository campaigns;
    @Autowired ProofFacade proof;
    @Autowired ProofReviewRepository reviewRepository;
    @Autowired ProofReviewMapper mapper;
    @Autowired AuditLogger audit;
    @Autowired CampaignOutbox outbox;
    @Autowired DisputeOpener disputeOpener;
    @Autowired PlatformTransactionManager tm;
    @Autowired InProcessBus bus;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired com.flavors.notification.api.NotificationWritePort notifications;
    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    // ---- T8: cancel vs a late payment -----------------------------------------------------------------------------

    enum First { CANCEL, ACTIVATION }

    @ParameterizedTest(name = "{0} is first in the lock queue")
    @EnumSource(First.class)
    void theFirstOfCancelAndActivationWinsAndTheOtherSeesItsState(First first) throws Exception {
        PayFixture f = payFixture();
        String reference = start(f);
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);

        Future<?> activation;
        Future<Object> cancel;
        try (LockChoreography race = new LockChoreography(jdbc, tx, "campaign", f.campaign())) {
            if (first == First.CANCEL) {
                cancel = race.queue(cancelAs(Side.BRAND, f.brand(), f.campaign()));
                activation = race.queue(() -> payments.reconcile(reference));
            } else {
                activation = race.queue(() -> payments.reconcile(reference));
                cancel = race.queue(cancelAs(Side.BRAND, f.brand(), f.campaign()));
            }
            race.open();
            activation.get(30, TimeUnit.SECONDS);
            assertThat(cancel.get(30, TimeUnit.SECONDS)).isInstanceOf(CancelCampaignResponse.class);
        }
        bus.drain();
        CancelCampaignResponse response = (CancelCampaignResponse) cancel.get();

        assertThat(status(f.campaign())).isEqualTo("CANCELLED");
        assertThat(rows("cancellation", f.campaign())).isEqualTo(1);
        assertThat(audits("CAMPAIGN_CANCELLED", f.campaign())).isEqualTo(1);
        if (first == First.CANCEL) {
            // Cancelled before the charge was applied: it was never held, and it stays recorded as money received.
            assertThat(response.stage()).isEqualTo("BEFORE_WORK");
            assertThat(response.outcome()).isEqualTo("NO_CHARGE");
            assertThat(escrow(f.campaign())).isEqualTo("PENDING");
            assertThat(chargeOutcome(reference)).isEqualTo("REFUSED:NOT_AWAITING_PAYMENT");
            assertThat(chargeStatus(reference)).isEqualTo("SUCCEEDED");
            assertThat(audits("CAMPAIGN_ACTIVATED", f.campaign())).isZero();
            assertThat(audits("PAYMENT_NOT_HELD", f.campaign())).isEqualTo(1);
            assertThat(messages("payment.cmd.close-payment-window", f.campaign())).isEqualTo(1);
            assertThat(messages("payment.cmd.refund-escrow", f.campaign())).isZero();
            assertThat(messages("payment.charge-received-not-held", f.campaign())).isEqualTo(1);
            assertThat(messages("payment.escrow-held", f.campaign())).isZero();
            assertRefundOperation(reference, "NOT_HELD_RETURN");
        } else {
            // The payment was held and activated first: the cancel that follows is a full refund of the held escrow.
            assertThat(response.stage()).isEqualTo("BEFORE_WORK");
            assertThat(response.outcome()).isEqualTo("FULL_REFUND");
            assertThat(escrow(f.campaign())).isEqualTo("HELD"); // payment refunds when it executes the command
            assertThat(chargeOutcome(reference)).isEqualTo("ACTIVATED:");
            assertThat(audits("CAMPAIGN_ACTIVATED", f.campaign())).isEqualTo(1);
            assertThat(audits("PAYMENT_NOT_HELD", f.campaign())).isZero();
            assertThat(messages("payment.cmd.refund-escrow", f.campaign())).isEqualTo(1);
            assertThat(messages("payment.cmd.close-payment-window", f.campaign())).isZero();
            assertThat(messages("payment.escrow-held", f.campaign())).isEqualTo(1);
            assertRefundOperation(reference, "CANCELLED_BEFORE_WORK");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profile_warning WHERE user_id = ?", Integer.class, f.brand()))
                .isEqualTo(1);
    }

    @Test // T8 in sequence: payment already closed its attempt; the money still arrives afterwards
    void aChargePaidAfterTheCancellationWasExecutedByPaymentIsReceivedNotHeldAndTheCampaignStaysCancelled() {
        PayFixture f = payFixture();
        String reference = start(f);
        cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(), UUID.randomUUID().toString());
        bus.drain(); // payment executes ClosePaymentWindow: the open attempt is marked FAILED
        assertThat(chargeStatus(reference)).isEqualTo("FAILED");

        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        payments.reconcile(reference);
        payments.reconcile(reference); // and a repeat
        bus.drain();

        assertThat(status(f.campaign())).isEqualTo("CANCELLED");
        assertThat(escrow(f.campaign())).isEqualTo("PENDING");
        assertThat(chargeStatus(reference)).as("money was received, so the charge is not left FAILED").isEqualTo("SUCCEEDED");
        assertThat(chargeOutcome(reference)).isEqualTo("REFUSED:NOT_AWAITING_PAYMENT");
        assertThat(audits("PAYMENT_NOT_HELD", f.campaign())).isEqualTo(1);
        assertThat(messages("payment.charge-received-not-held", f.campaign())).isEqualTo(1);
        assertThat(audits("CAMPAIGN_ACTIVATED", f.campaign())).isZero();
        assertThat(messages("payment.cmd.refund-escrow", f.campaign())).isZero();
    }

    private void assertRefundOperation(String reference, String reason) {
        assertThat(jdbc.queryForMap("""
                SELECT r.reason, r.status FROM escrow_refund_operation r
                JOIN payment_transaction t ON t.id = r.charge_transaction_id WHERE t.provider_ref = ?
                """, reference)).containsEntry("reason", reason).containsEntry("status", "AUTHORIZED");
    }

    // ---- T10: cancel vs approval and Timer C ----------------------------------------------------------------------

    enum Release { APPROVE, TIMER_C }

    enum Order {
        APPROVE_THEN_CANCEL(Release.APPROVE, false),
        CANCEL_THEN_APPROVE(Release.APPROVE, true),
        TIMER_C_THEN_CANCEL(Release.TIMER_C, false),
        CANCEL_THEN_TIMER_C(Release.TIMER_C, true);

        final Release release;
        final boolean cancelFirst;

        Order(Release release, boolean cancelFirst) {
            this.release = release;
            this.cancelFirst = cancelFirst;
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Order.class)
    void aCancelNeverBeatsAnApprovalOrTimerCAndTheReleaseIsAuthorizedExactlyOnce(Order order) throws Exception {
        ProofFixture f = proofFixture();
        ProofReviewServiceImpl lateTimerC = new ProofReviewServiceImpl(campaigns, proof, reviewRepository, mapper, audit,
                outbox, disputeOpener, notifications, Clock.fixed(Instant.now().plus(Duration.ofDays(6)), ZoneOffset.UTC));
        TransactionTemplate newTx = new TransactionTemplate(tm);
        newTx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        Callable<Object> release = () -> {
            try {
                return switch (order.release) {
                    case APPROVE -> reviews.review(f.brand(), f.campaign(), f.submission(),
                            new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
                    case TIMER_C -> newTx.execute(s -> lateTimerC.authorizeOverdue(f.campaign()));
                };
            } catch (RuntimeException e) {
                return e;
            }
        };
        Callable<Object> cancel = cancelAs(Side.CREATOR, f.creator(), f.campaign());

        List<Future<Object>> outcomes = new ArrayList<>();
        try (LockChoreography race = new LockChoreography(jdbc, tx, "campaign", f.campaign())) {
            outcomes.add(race.queue(order.cancelFirst ? cancel : release));
            outcomes.add(race.queue(order.cancelFirst ? release : cancel));
            race.open();
        }
        Object first = outcomes.get(0).get(30, TimeUnit.SECONDS);
        Object second = outcomes.get(1).get(30, TimeUnit.SECONDS);
        bus.drain();
        Object cancelResult = order.cancelFirst ? first : second;
        Object releaseResult = order.cancelFirst ? second : first;

        if (order.cancelFirst) {
            // The cancel was first in the lock queue. The proof was submitted, so work started: the cancel opens the dispute
            // (EEC-54) and the campaign is DISPUTED. The release that queued behind it finds the campaign no longer
            // awaiting a review (an approval is refused, Timer C does nothing): nothing is authorized, the payment freezes.
            assertThat(cancelResult).isInstanceOfSatisfying(CancelCampaignResponse.class, r -> {
                assertThat(r.stage()).isEqualTo("WORK_STARTED");
                assertThat(r.outcome()).isEqualTo("DISPUTE_OPENED");
            });
            assertThat(releaseResult).isInstanceOfAny(DeliveryProofConflictException.class, Boolean.class);
            if (releaseResult instanceof Boolean timerCAuthorized) {
                assertThat(timerCAuthorized).as("Timer C finds a disputed campaign and does nothing").isFalse();
            }
            assertThat(messages("payment.cmd.authorize-release", f.campaign())).isZero();
            assertThat(messages("payment.cmd.freeze-escrow", f.campaign())).isEqualTo(1);
            assertThat(messages("payment.cmd.refund-escrow", f.campaign())).isZero();
            assertThat(messages("payment.cmd.close-payment-window", f.campaign())).isZero();
            assertThat(rows("cancellation", f.campaign())).isEqualTo(1);
            assertThat(rows("dispute", f.campaign())).isEqualTo(1);
            assertThat(status(f.campaign())).isEqualTo("DISPUTED");
            assertThat(escrow(f.campaign())).as("payment executed the freeze").isEqualTo("FROZEN");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_release_operation WHERE escrow_id = ?",
                    Integer.class, f.escrow())).isZero();
            assertThat(jdbc.queryForObject("SELECT release_authorized_at IS NULL FROM campaign WHERE id = ?",
                    Boolean.class, f.campaign())).isTrue();
        } else {
            // The release was first: it is irrevocable, so the cancel that follows is refused for good and opens nothing.
            assertThat(releaseResult).as("the release is not a failure").isNotInstanceOf(Exception.class);
            assertThat(cancelResult).isInstanceOf(CampaignCancellationException.class);
            assertThat(messages("payment.cmd.authorize-release", f.campaign())).isEqualTo(1);
            assertThat(messages("payment.cmd.refund-escrow", f.campaign())).isZero();
            assertThat(messages("payment.cmd.freeze-escrow", f.campaign())).isZero();
            assertThat(messages("payment.cmd.close-payment-window", f.campaign())).isZero();
            assertThat(rows("cancellation", f.campaign())).isZero();
            assertThat(rows("dispute", f.campaign())).isZero();
            assertThat(status(f.campaign())).isEqualTo("PROOF_SUBMITTED");
            assertThat(escrow(f.campaign())).isEqualTo("HELD");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_release_operation WHERE escrow_id = ?",
                    Integer.class, f.escrow())).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT release_source FROM campaign WHERE id = ?", String.class,
                    f.campaign())).isEqualTo(order.release == Release.APPROVE ? "APPROVAL" : "TIMER_C");
            assertThat(audits("CAMPAIGN_CANCELLATION_REQUESTED_AFTER_WORK_STARTED", f.campaign())).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign()))
                .as("one decision, one version bump").isEqualTo(1L);
        assertThat(bus.deadLetters()).isEmpty();
    }

    // ---- T11: cancel after release authorization -------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Side.class)
    void afterTheReleaseIsAuthorizedACancelIsRefusedWithNoCommandWhoeverAsks(Side side) {
        ProofFixture f = proofFixture();
        reviews.review(f.brand(), f.campaign(), f.submission(), new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
        bus.drain();
        long version = jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign());
        long commandsBefore = messagesOfAnyType(f.campaign());

        assertThatThrownBy(() -> cancellations.cancel(side, side == Side.BRAND ? f.brand() : f.creator(), f.campaign(),
                UUID.randomUUID().toString()))
                .isInstanceOf(CampaignCancellationException.class).hasMessageContaining("authorized for release");
        bus.drain();

        assertThat(status(f.campaign())).isEqualTo("PROOF_SUBMITTED");
        assertThat(jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign()))
                .isEqualTo(version);
        assertThat(messagesOfAnyType(f.campaign())).as("no command, no event").isEqualTo(commandsBefore);
        assertThat(rows("cancellation", f.campaign())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profile_warning WHERE campaign_id = ?", Integer.class,
                f.campaign())).isZero();
        assertThat(escrow(f.campaign())).isEqualTo("HELD");
    }

    @Test
    void aCompletedCampaignCannotBeCancelledEither() {
        ProofFixture f = proofFixture();
        jdbc.update("UPDATE campaign SET status = 'COMPLETED', money_outcome = 'RELEASED' WHERE id = ?", f.campaign());

        assertThatThrownBy(() -> cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), UUID.randomUUID().toString()))
                .isInstanceOf(CampaignCancellationException.class);
        assertThat(status(f.campaign())).isEqualTo("COMPLETED");
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private Callable<Object> cancelAs(Side side, long userId, long campaign) {
        return () -> {
            try {
                return cancellations.cancel(side, userId, campaign, UUID.randomUUID().toString());
            } catch (RuntimeException e) {
                return e;
            }
        };
    }

    private String start(PayFixture f) {
        payments.startPayment(f.brand(), f.campaign(), UUID.randomUUID().toString());
        return jdbc.queryForObject("""
                SELECT t.provider_ref FROM payment_transaction t JOIN escrow_payment e ON t.escrow_id = e.id
                WHERE e.campaign_id = ? ORDER BY t.id LIMIT 1
                """, String.class, f.campaign());
    }

    private String status(long campaign) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, campaign);
    }

    private String escrow(long campaign) {
        return jdbc.queryForObject("SELECT status FROM escrow_payment WHERE campaign_id = ?", String.class, campaign);
    }

    private String chargeOutcome(String reference) {
        return jdbc.queryForObject("SELECT coalesce(activation_outcome, '') || ':' || coalesce(activation_refused_reason, '') "
                + "FROM payment_transaction WHERE provider_ref = ?", String.class, reference);
    }

    private String chargeStatus(String reference) {
        return jdbc.queryForObject("SELECT status FROM payment_transaction WHERE provider_ref = ?", String.class, reference);
    }

    private int rows(String table, long campaign) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE campaign_id = ?", Integer.class, campaign);
    }

    private int audits(String action, long campaign) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_id = ? "
                + "AND entity_type IN ('campaign', 'escrow_payment')", Integer.class, action, campaign);
    }

    private int messages(String type, long campaign) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                Integer.class, type, Long.toString(campaign));
    }

    private long messagesOfAnyType(long campaign) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE payload->>'campaignId' = ?", Long.class,
                Long.toString(campaign));
    }

    private PayFixture payFixture() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        people(brand, creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Cancel race', 'AWAITING_PAYMENT', 50000, 65000, current_date + 3, current_date + 10,
                        now() - interval '2 days', now() - interval '1 day', now() + interval '2 days')
                RETURNING id
                """, Long.class, brand, creator);
        return new PayFixture(brand, creator, campaign);
    }

    private ProofFixture proofFixture() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        people(brand, creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date, proof_review_deadline)
                VALUES (?, ?, 'Cancel vs release', 'PROOF_SUBMITTED', 20000, 20000, current_date - 1, current_date + 5,
                    now() + interval '5 days') RETURNING id
                """, Long.class, brand, creator);
        long escrow = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 20000, 'test-only', 'HELD', now()) RETURNING id", Long.class, campaign, creator);
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, campaign);
        jdbc.update("UPDATE campaign SET current_submission_id = ?, current_submission_round = 1 WHERE id = ?",
                submission, campaign);
        return new ProofFixture(brand, creator, campaign, escrow, submission);
    }

    private void people(long brand, long creator) {
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'K', '70000000')",
                brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Lara', 'Burgers', 'Beirut', 1000, 5000)", creator);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record PayFixture(long brand, long creator, long campaign) {
    }

    private record ProofFixture(long brand, long creator, long campaign, long escrow, long submission) {
    }
}
