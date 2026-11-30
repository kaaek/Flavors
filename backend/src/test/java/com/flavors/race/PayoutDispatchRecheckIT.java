package com.flavors.race;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.campaign.api.ReleaseAuthorizationState;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.service.CampaignCancellationService;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.exception.CampaignCancellationException;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.payment.provider.PayoutRequest;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.provider.PayoutResult;
import com.flavors.payment.provider.SimulatedPayoutProvider;
import com.flavors.payment.service.EscrowCommandService;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.entity.Notification;
import com.flavors.platform.messaging.testing.InProcessBus;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.springframework.test.context.ActiveProfiles;

/**
 * EEC-95 P2c, the payout dispatch re-check (design R2, R12, R14; tests T15, T17 and the "irrevocable authorization"
 * guarantee they rest on).
 *
 * <p>A transfer cannot be rolled back, so payment asks campaign once more just before it dispatches, and fails closed.
 * The check alone would be a time-of-check/time-of-use race: campaign could freeze the campaign a moment after answering
 * yes. What closes it is that campaign's authorization is irrevocable. The tests prove both halves in the order a real
 * incident would happen: campaign unreachable at the check (nothing leaves, and it goes out exactly once when campaign is
 * back), and a rejection and a freeze command arriving while the transfer is in flight (both refused, the transfer is
 * recorded and the campaign completes).
 */
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, PayoutDispatchRecheckIT.Doubles.class})
@SpringBootTest(properties = {"flavors.payout.mode=disabled", "flavors.payout.processing-cron=-"})
class PayoutDispatchRecheckIT {

    static final AtomicBoolean CAMPAIGN_DOWN = new AtomicBoolean();
    static final AtomicBoolean CAMPAIGN_DENIES_RELEASE = new AtomicBoolean();
    static final AtomicInteger CHECKS = new AtomicInteger();

    @TestConfiguration(proxyBeanMethods = false)
    static class Doubles {

        @Bean
        @Primary
        CampaignFacade checkedCampaignFacade(@Qualifier("campaignFacadeImpl") CampaignFacade real) {
            return (CampaignFacade) Proxy.newProxyInstance(CampaignFacade.class.getClassLoader(),
                    new Class<?>[] {CampaignFacade.class}, (proxy, method, args) -> {
                        if (method.getName().equals("releaseAuthorization")) {
                            CHECKS.incrementAndGet();
                            if (CAMPAIGN_DOWN.get()) {
                                throw new CampaignUnavailableException("campaign did not answer in time (test)", null);
                            }
                            if (CAMPAIGN_DENIES_RELEASE.get()) {
                                return new ReleaseAuthorizationState(false, null, null, null, null, 0, 0);
                            }
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        @Bean
        @Primary
        SpyProvider spyPayoutProvider() {
            return new SpyProvider();
        }
    }

    static class SpyProvider extends SimulatedPayoutProvider {
        final AtomicInteger submits = new AtomicInteger();
        volatile Runnable whileTheTransferIsInFlight;
        boolean rejectDispatch;

        @Override
        public PayoutResult submit(PayoutRequest request) {
            submits.incrementAndGet();
            Runnable hook = whileTheTransferIsInFlight;
            if (hook != null) {
                hook.run();
            }
            return rejectDispatch ? new PayoutResult(PayoutResult.Outcome.FAILED, request, null, true)
                    : super.submit(request);
        }
    }

    @Autowired ProofReviewService reviews;
    @Autowired CampaignCancellationService cancellations;
    @Autowired EscrowPayoutService payouts;
    @Autowired EscrowCommandService commands;
    @Autowired SpyProvider provider;
    @Autowired InProcessBus bus;
    @Autowired JdbcTemplate jdbc;
    @Autowired PaymentMonitoring monitoring;

    @BeforeEach
    void settle() {
        CAMPAIGN_DOWN.set(false);
        CAMPAIGN_DENIES_RELEASE.set(false);
        CHECKS.set(0);
        provider.submits.set(0);
        provider.whileTheTransferIsInFlight = null;
        provider.rejectDispatch = false;
        bus.reset();
        bus.drain();
    }

    @Test // T15: campaign does not answer, repeatedly; nothing is dispatched, nothing is consumed, and it goes out once later
    void aCampaignThatDoesNotAnswerAtTheCheckNeverLetsAnyMoneyLeaveAndTheReleaseGoesOutOnceWhenItIsBack() {
        Fixture f = approvedRelease();
        CAMPAIGN_DOWN.set(true);

        // EEC-110 T15: the stuck-operation alert of EEC-108 (an ERROR log line, at most once a day) after ten failed
        // checks, and the admin payment-monitoring view flags the payout.
        failChecks(f, 9);
        assertThat(operation(f, "authorization_check_alerted_at")).isNull();
        assertThat(alertAudits(f)).isZero();
        assertThat(flaggedInMonitoring(f)).isFalse();
        failChecks(f, 1);
        Object alertedAt = operation(f, "authorization_check_alerted_at");
        assertThat(alertedAt).isNotNull();
        assertThat(alertAudits(f)).isOne();
        assertThat(flaggedInMonitoring(f)).isTrue();
        failChecks(f, 2);
        assertThat(operation(f, "authorization_check_alerted_at")).isEqualTo(alertedAt);
        assertThat(alertAudits(f)).isOne();

        assertThat(CHECKS.get()).isEqualTo(12);
        assertThat(provider.submits.get()).isZero();
        assertThat(operation(f, "status")).isEqualTo("AUTHORIZED");
        assertThat(operation(f, "lease_token")).isNull();
        assertThat(operation(f, "payment_transaction_id")).isNull();
        assertThat(operation(f, "dispatch_attempts")).isEqualTo(0);
        assertThat(operation(f, "authorization_check_failures")).isEqualTo(12);
        assertThat(escrow(f)).isEqualTo("HELD");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_transaction WHERE escrow_id = ? AND type = 'RELEASE'",
                Integer.class, f.escrow())).isZero();

        CAMPAIGN_DOWN.set(false);
        assertThat(payouts.processOperation(f.operation())).isTrue();
        assertThat(payouts.processOperation(f.operation())).isFalse(); // already confirmed
        bus.drain();

        assertThat(provider.submits.get()).isEqualTo(1);
        assertThat(operation(f, "status")).isEqualTo("CONFIRMED");
        assertThat(operation(f, "authorization_check_failures")).isEqualTo(0);
        assertThat(operation(f, "authorization_check_alerted_at")).isNull();
        assertThat(flaggedInMonitoring(f)).isFalse();
        assertThat(escrow(f)).isEqualTo("RELEASED");
        assertThat(campaign(f)).isEqualTo("COMPLETED");
    }

    @Test
    void aValidCheckResetsTheStreakBeforeANewDispatchRetry() {
        Fixture f = approvedRelease();
        CAMPAIGN_DENIES_RELEASE.set(true);
        failChecks(f, 10);
        assertThat(alertAudits(f)).isOne();

        provider.rejectDispatch = true;
        CAMPAIGN_DENIES_RELEASE.set(false);
        assertThat(payouts.processOperation(f.operation())).isTrue();
        assertThat(operation(f, "status")).isEqualTo("FAILED");
        assertThat(operation(f, "authorization_check_failures")).isEqualTo(0);
        assertThat(operation(f, "authorization_check_alerted_at")).isNull();
        jdbc.update("UPDATE escrow_release_operation SET next_attempt_at = now() - interval '1 minute' WHERE id = ?",
                f.operation());

        CAMPAIGN_DENIES_RELEASE.set(true);
        failChecks(f, 9);
        assertThat(alertAudits(f)).isOne();
        failChecks(f, 1);
        assertThat(alertAudits(f)).isEqualTo(2);
        assertThat(provider.submits.get()).isEqualTo(1);
    }

    @Test // R12: once the check said yes, no rejection and no freeze command can stop or undo the transfer
    void aRejectionAndAFreezeCommandWhileTheTransferIsInFlightAreRefusedAndTheTransferIsRecordedAndCompleted() {
        Fixture f = approvedRelease();
        long version = jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign());
        AtomicInteger refusedRejections = new AtomicInteger();
        provider.whileTheTransferIsInFlight = () -> {
            // The brand tries to reject the work it already approved, in the middle of the transfer.
            assertThatThrownBy(() -> reviews.review(f.brand(), f.campaign(), f.submission(),
                    new ProofReviewRequest(ProofReviewDecision.REJECTED, "Changed my mind")))
                    .isInstanceOf(DeliveryProofConflictException.class);
            refusedRejections.incrementAndGet();
            // And a freeze command (forged or from a bug) reaches payment with a version newer than anything seen.
            commands.freezeEscrow(UUID.randomUUID(), new FreezeEscrowV1(f.campaign(), "REJECTION", null, null,
                    version + 10));
        };

        assertThat(payouts.processOperation(f.operation())).isTrue();
        bus.drain();

        assertThat(refusedRejections.get()).isEqualTo(1);
        assertThat(provider.submits.get()).isEqualTo(1);
        assertThat(operation(f, "status")).isEqualTo("CONFIRMED"); // the transfer is recorded in full (T17)
        assertThat(escrow(f)).isEqualTo("RELEASED"); // never frozen
        assertThat(campaign(f)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'ESCROW_FROZEN' AND entity_id = ?",
                Integer.class, f.escrow())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'PROOF_REJECTED' "
                + "AND entity_id = ?", Integer.class, f.campaign())).isZero();
        // The forged freeze was answered with a rejection event for operations; campaign audits it and undoes nothing.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'PAYMENT_COMMAND_REJECTED' "
                + "AND entity_type = 'campaign' AND entity_id = ?", Integer.class, f.campaign())).isEqualTo(1);
    }

    @Test // T11 (EEC-55): a cancel from either side while the transfer is in flight is refused, and the transfer completes
    void aCancelFromEitherSideWhileTheTransferIsInFlightIsRefusedAndTheTransferIsRecordedAndCompleted() {
        Fixture f = approvedRelease();
        long creator = jdbc.queryForObject("SELECT creator_id FROM campaign WHERE id = ?", Long.class, f.campaign());
        long version = jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign());
        AtomicInteger refusedCancels = new AtomicInteger();
        provider.whileTheTransferIsInFlight = () -> {
            assertThatThrownBy(() -> cancellations.cancel(CampaignCancellationService.Side.BRAND, f.brand(),
                    f.campaign(), UUID.randomUUID().toString())).isInstanceOf(CampaignCancellationException.class);
            assertThatThrownBy(() -> cancellations.cancel(CampaignCancellationService.Side.CREATOR, creator,
                    f.campaign(), UUID.randomUUID().toString())).isInstanceOf(CampaignCancellationException.class);
            refusedCancels.addAndGet(2);
        };

        assertThat(payouts.processOperation(f.operation())).isTrue();
        bus.drain();

        assertThat(refusedCancels.get()).isEqualTo(2);
        assertThat(provider.submits.get()).isEqualTo(1);
        assertThat(operation(f, "status")).isEqualTo("CONFIRMED");
        assertThat(escrow(f)).isEqualTo("RELEASED"); // never refunded
        assertThat(campaign(f)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign()))
                .isEqualTo(version + 1); // only the completion
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.cmd.refund-escrow' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()))).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cancellation WHERE campaign_id = ?", Integer.class,
                f.campaign())).isZero();
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private void failChecks(Fixture f, int attempts) {
        for (int attempt = 0; attempt < attempts; attempt++) {
            assertThat(payouts.processOperation(f.operation())).isFalse();
        }
    }

    private int alertAudits(Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_type = ? AND entity_id = ?",
                Integer.class, Notification.PAYOUT_AUTHORIZATION_CHECK_FAILED, "escrow_release_operation", f.operation());
    }

    private boolean flaggedInMonitoring(Fixture f) {
        return monitoring.snapshots(List.of(f.campaign())).get(f.campaign()).needsReview();
    }

    private Fixture approvedRelease() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Brand', 'K', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date, proof_review_deadline)
                VALUES (?, ?, 'Recheck', 'PROOF_SUBMITTED', 20000, 20000, current_date, current_date,
                    now() + interval '5 days') RETURNING id
                """, Long.class, brand, creator);
        long escrow = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 20000, 'test-only', 'HELD', now()) RETURNING id", Long.class, campaign, creator);
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, campaign);
        jdbc.update("UPDATE campaign SET current_submission_id = ?, current_submission_round = 1 WHERE id = ?",
                submission, campaign);
        reviews.review(brand, campaign, submission, new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
        bus.drain(); // payment executes campaign's AuthorizeRelease
        long operation = jdbc.queryForObject("SELECT id FROM escrow_release_operation WHERE escrow_id = ?", Long.class,
                escrow);
        return new Fixture(brand, campaign, escrow, submission, operation);
    }

    private Object operation(Fixture f, String column) {
        return jdbc.queryForList("SELECT " + column + " FROM escrow_release_operation WHERE id = ?", f.operation())
                .get(0).get(column);
    }

    private String escrow(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM escrow_payment WHERE id = ?", String.class, f.escrow());
    }

    private String campaign(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign());
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long campaign, long escrow, long submission, long operation) {
    }
}
