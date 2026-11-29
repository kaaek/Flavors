package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.proof.TestProofSubmitter;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.payment.enums.ReleaseAuthorizationSource;
import com.flavors.enums.Role;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.campaign.service.ProofReviewService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "flavors.escrow.release-deadline-cron=-")
class EscrowFreezingIT {
    @Autowired ProofReviewService reviews;
    @Autowired TestProofSubmitter proofs;
    @Autowired InProcessBus bus;
    @Autowired EscrowReleaseOperationRepository operations;
    @Autowired EscrowPaymentRepository escrows;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain(); // messages left behind by other tests must not leak into this one
    }

    @Test
    void rejectionOpensTheDisputeCommandsTheFreezeAndPaymentFreezesOnceAndTheRejectionRemainsVisible() {
        Fixture f = fixture();
        var rejected = reject(f);
        assertThat(reject(f)).isEqualTo(rejected);
        // Campaign decided and wrote the command in the review's transaction; payment has not frozen anything yet.
        assertThat(status(f)).isEqualTo("HELD");
        assertThat(commands(f)).isEqualTo(1);
        bus.drain();
        assertFrozen(f);
        assertThat(audits(f, "ESCROW_FROZEN")).isEqualTo(1);
        assertThat(audits(f, "PROOF_REJECTED")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT proof_review_deadline IS NULL FROM campaign WHERE id = ?",
                Boolean.class, f.campaign())).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM proof_review WHERE submission_id = ?",
                Integer.class, f.submission())).isEqualTo(1);
        for (var viewer : List.of(Role.BRAND, Role.CREATOR)) {
            var history = reviews.history(viewer == Role.BRAND ? f.brand() : f.creator(), viewer, f.campaign());
            assertThat(history.reviews()).singleElement().satisfies(r -> {
                assertThat(r.id()).isEqualTo(rejected.id());
                assertThat(r.decision()).isEqualTo(ProofReviewDecision.REJECTED);
                assertThat(r.reason()).isEqualTo("Missing delivery");
            });
        }
        // EEC-54, FR-F8.1: the rejection opened the dispute (REJECTION, open, three days of evidence), and the freeze
        // command names it.
        assertThat(jdbc.queryForMap("SELECT origin, status, review_id, opened_by, "
                + "evidence_deadline = opened_at + interval '3 days' AS three_days FROM dispute WHERE campaign_id = ?",
                f.campaign())).containsEntry("origin", "REJECTION").containsEntry("status", "OPEN")
                .containsEntry("review_id", rejected.id()).containsEntry("opened_by", f.brand())
                .containsEntry("three_days", true);
        assertThat(jdbc.queryForObject("SELECT (payload->>'disputeId')::bigint = (SELECT id FROM dispute WHERE "
                + "campaign_id = ?) FROM outbox WHERE type = 'payment.cmd.freeze-escrow' AND payload->>'campaignId' = ?",
                Boolean.class, f.campaign(), Long.toString(f.campaign()))).isTrue();
        assertThat(reviews.authorizeOverdue(f.campaign())).isFalse();
        assertThatThrownBy(() -> reviews.review(f.brand(), f.campaign(), f.submission(),
                new ProofReviewRequest(ProofReviewDecision.APPROVED, null)))
                .isInstanceOf(DeliveryProofConflictException.class);
        assertThat(commands(f)).isEqualTo(1);
    }

    @Test
    void identicalFreezeCommandDeliveredAgainOrALaterOneAtTheSameVersionChangesNothing() {
        Fixture f = fixture();
        reject(f);
        bus.drain();
        String commandId = jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = "
                + "'payment.cmd.freeze-escrow' AND payload->>'campaignId' = ?", String.class, Long.toString(f.campaign()));

        bus.redeliver(commandId);

        assertFrozen(f);
        assertThat(audits(f, "ESCROW_FROZEN")).isEqualTo(1);
        assertThat(bus.deadLetters()).isEmpty();
    }

    @Test
    void callerRollbackRestoresReviewCommandDeadlineAndAuditsTogether() {
        Fixture f = fixture();
        tx.executeWithoutResult(s -> {
            reject(f);
            assertThat(commands(f)).isEqualTo(1);
            s.setRollbackOnly();
        });
        assertUnchanged(f);
        reject(f);
        bus.drain();
        assertFrozen(f);
    }

    @Test
    void anAuditFailureOnCampaignsSideRollsBackTheWholeRejection() {
        Fixture f = fixture();
        jdbc.execute("CREATE FUNCTION step5_fail_freeze() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF "
                + "NEW.action = 'PROOF_REJECTED' AND NEW.details->>'campaignId' = '" + f.campaign()
                + "' THEN RAISE EXCEPTION 'test interruption'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER step5_fail_freeze BEFORE INSERT ON audit_log "
                + "FOR EACH ROW EXECUTE FUNCTION step5_fail_freeze()");
        try {
            assertThatThrownBy(() -> reject(f)).isInstanceOf(RuntimeException.class);
            assertUnchanged(f);
            assertThat(commands(f)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER step5_fail_freeze ON audit_log");
            jdbc.execute("DROP FUNCTION step5_fail_freeze()");
        }
        reject(f);
        bus.drain();
        assertFrozen(f);
    }

    @Test
    void aFailureWhilePaymentFreezesRollsBackOnlyPaymentsStepAndTheCommandIsRetried() {
        Fixture f = fixture();
        jdbc.execute("CREATE FUNCTION step5_fail_freeze() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF "
                + "NEW.id = " + f.escrow() + " AND NEW.status = 'FROZEN' THEN RAISE EXCEPTION 'test interruption'; "
                + "END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER step5_fail_freeze BEFORE UPDATE ON escrow_payment "
                + "FOR EACH ROW EXECUTE FUNCTION step5_fail_freeze()");
        try {
            reject(f); // campaign's decision stands: the review is stored and the command is written
            bus.deliverOutbox();
            assertThat(status(f)).isEqualTo("HELD");
            assertThat(audits(f, "ESCROW_FROZEN")).isZero();
            assertThat(bus.parked()).hasSize(1);
        } finally {
            jdbc.execute("DROP TRIGGER step5_fail_freeze ON escrow_payment");
            jdbc.execute("DROP FUNCTION step5_fail_freeze()");
        }
        bus.drain();
        assertFrozen(f);
        assertThat(audits(f, "ESCROW_FROZEN")).isEqualTo(1);
        assertThat(audits(f, "PROOF_REJECTED")).isEqualTo(1);
    }

    @Test
    void concurrentIdenticalRejectionsFreezeAndAuditExactlyOnce() throws Exception {
        Fixture f = fixture();
        CountDownLatch start = new CountDownLatch(1);
        var a = async(start, () -> reject(f));
        var b = async(start, () -> reject(f));
        start.countDown();
        assertThat(a.get(20, TimeUnit.SECONDS)).isEqualTo(b.get(20, TimeUnit.SECONDS));
        assertThat(commands(f)).isEqualTo(1);
        bus.drain();
        assertFrozen(f);
        assertThat(audits(f, "ESCROW_FROZEN")).isEqualTo(1);
        assertThat(audits(f, "PROOF_REJECTED")).isEqualTo(1);
    }

    @Test
    void committedRejectionBeatsAWaitingTimerCandidate() throws Exception {
        Fixture f = fixture();
        CountDownLatch rejected = new CountDownLatch(1);
        CountDownLatch timerStarted = new CountDownLatch(1);
        var rejection = CompletableFuture.runAsync(() -> tx.executeWithoutResult(s -> {
            reject(f);
            rejected.countDown();
            await(timerStarted);
        }));
        await(rejected);
        var timer = CompletableFuture.supplyAsync(() -> {
            timerStarted.countDown();
            return reviews.authorizeOverdue(f.campaign());
        });
        rejection.get(20, TimeUnit.SECONDS);
        assertThat(timer.get(20, TimeUnit.SECONDS)).isFalse();
        bus.drain();
        assertFrozen(f);
        // Even stale data/candidate selection cannot override the persisted rejection or frozen escrow.
        jdbc.update("UPDATE campaign SET proof_review_deadline = now() - interval '1 second' WHERE id = ?", f.campaign());
        assertThat(reviews.authorizeOverdue(f.campaign())).isFalse();
        assertThat(reviews.findOverdueCampaignIds()).doesNotContain(f.campaign());
        assertThat(operations.findByEscrowId(f.escrow())).isEmpty();
    }

    @Test
    void expirationRacingWithRejectionAuthorizesWithoutAcceptingALateRejection() throws Exception {
        Fixture f = fixture();
        jdbc.update("UPDATE campaign SET proof_review_deadline = now() - interval '1 second' WHERE id = ?", f.campaign());
        CountDownLatch start = new CountDownLatch(1);
        var timer = async(start, () -> reviews.authorizeOverdue(f.campaign()));
        var rejection = async(start, () -> {
            try { reject(f); return true; }
            catch (DeliveryProofConflictException expected) { return false; }
        });
        start.countDown();
        assertThat(timer.get(20, TimeUnit.SECONDS)).isTrue();
        assertThat(rejection.get(20, TimeUnit.SECONDS)).isFalse();
        bus.drain();
        assertThat(status(f)).isEqualTo("HELD");
        assertThat(operationCount(f)).isEqualTo(1);
        assertThat(commands(f)).isZero();
        assertThat(audits(f, "ESCROW_FROZEN")).isZero();
        assertThat(audits(f, "PROOF_REJECTED")).isZero();
    }

    @Test
    void anotherBrandCannotRejectOrFreezeTheOwnersEscrow() {
        Fixture f = fixture();
        long foreignBrand = user("BRAND");
        assertThatThrownBy(() -> reviews.review(foreignBrand, f.campaign(), f.submission(),
                new ProofReviewRequest(ProofReviewDecision.REJECTED, "Missing delivery")))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        assertUnchanged(f);
    }

    @ParameterizedTest
    @EnumSource(value = ProofReviewDecision.class, names = {"APPROVED", "CORRECTIONS_REQUESTED"})
    void approvalAndCorrectionsKeepEscrowHeld(ProofReviewDecision decision) {
        Fixture f = fixture();
        reviews.review(f.brand(), f.campaign(), f.submission(), new ProofReviewRequest(decision, null));
        bus.drain();
        assertThat(status(f)).isEqualTo("HELD");
        assertThat(commands(f)).isZero();
        assertThat(audits(f, "ESCROW_FROZEN")).isZero();
    }

    @Test
    void anAuthorizedReleaseIsIrrevocableSoCampaignRefusesAConflictingRejection() {
        Fixture f = fixture();
        // Campaign authorized the release (Timer C): from then on it refuses everything except COMPLETED.
        jdbc.update("UPDATE campaign SET release_authorized_at = now(), release_source = 'TIMER_C', "
                + "release_submission_id = ? WHERE id = ?", f.submission(), f.campaign());
        assertThatThrownBy(() -> reject(f)).isInstanceOf(DeliveryProofConflictException.class);
        bus.drain();
        assertThat(status(f)).isEqualTo("HELD");
        assertThat(audits(f, "PROOF_REJECTED")).isZero();
        assertThat(audits(f, "ESCROW_FROZEN")).isZero();
        assertThat(commands(f)).isZero();
    }

    @Test
    void paymentRefusesToFreezeAnEscrowThatAlreadyHasAReleaseOperation() {
        Fixture f = fixture();
        // A contract violation (campaign's irrevocability makes it impossible): payment never freezes over a release.
        operations.saveAndFlush(new EscrowReleaseOperation(f.escrow(), f.submission(), null,
                ReleaseAuthorizationSource.TIMER_C, 20000, Instant.now()));
        reject(f);
        bus.drain();
        assertThat(status(f)).isEqualTo("HELD");
        assertThat(audits(f, "ESCROW_FROZEN")).isZero();
        assertThat(operationCount(f)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.command-rejected' "
                + "AND payload->>'campaignId' = ? AND payload->>'reason' = 'RELEASE_ALREADY_AUTHORIZED'",
                Integer.class, Long.toString(f.campaign()))).isEqualTo(1);
    }

    @Test
    void anIdenticalRetryOfARejectionWritesNoSecondCommandOrAudit() {
        Fixture f = fixture();
        long reviewId = reject(f).id();
        assertThat(reject(f).id()).isEqualTo(reviewId);
        assertThat(reject(f).id()).isEqualTo(reviewId);
        bus.drain();
        assertFrozen(f);
        assertThat(commands(f)).isEqualTo(1);
        assertThat(audits(f, "ESCROW_FROZEN")).isEqualTo(1);
        assertThat(audits(f, "PROOF_REJECTED")).isEqualTo(1);
    }

    @Test
    void aFreezeThatArrivesBeforeTheHoldIsRetriedNotRejected() {
        Fixture f = fixture();
        jdbc.update("UPDATE escrow_payment SET status = 'PENDING', held_at = NULL WHERE id = ?", f.escrow());
        reject(f);
        bus.deliverOutbox();
        assertThat(bus.parked()).hasSize(1);
        assertThat(status(f)).isEqualTo("PENDING");
        jdbc.update("UPDATE escrow_payment SET status = 'HELD', held_at = now() WHERE id = ?", f.escrow());
        bus.drain();
        assertFrozen(f);
    }

    private com.flavors.campaign.dto.ProofReviewResponse reject(Fixture f) {
        return reviews.review(f.brand(), f.campaign(), f.submission(),
                new ProofReviewRequest(ProofReviewDecision.REJECTED, "Missing delivery"));
    }

    private void assertFrozen(Fixture f) {
        assertThat(status(f)).isEqualTo("FROZEN");
        assertThat(operationCount(f)).isZero();
        // A rejection leaves the campaign DISPUTED (no new status), the escrow FROZEN, and nothing released.
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign()))
                .isEqualTo("DISPUTED");
        assertThat(jdbc.queryForObject("SELECT amount_cents = 20000 AND fee_cents = 0 AND creator_net_cents = 0 "
                + "AND refunded_cents = 0 AND released_at IS NULL FROM escrow_payment WHERE id = ?",
                Boolean.class, f.escrow())).isTrue();
    }

    private void assertUnchanged(Fixture f) {
        assertThat(status(f)).isEqualTo("HELD");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM proof_review WHERE submission_id = ?",
                Integer.class, f.submission())).isZero();
        assertThat(jdbc.queryForObject("SELECT proof_review_deadline IS NOT NULL FROM campaign WHERE id = ?",
                Boolean.class, f.campaign())).isTrue();
        assertThat(audits(f, "PROOF_REJECTED")).isZero();
        assertThat(audits(f, "ESCROW_FROZEN")).isZero();
        assertThat(operationCount(f)).isZero();
    }

    private int commands(Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.cmd.freeze-escrow' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()));
    }

    private int audits(Fixture f, String action) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND details->>'campaignId' = ?",
                Integer.class, action, Long.toString(f.campaign()));
    }

    private String status(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM escrow_payment WHERE id = ?", String.class, f.escrow());
    }

    private int operationCount(Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM escrow_release_operation WHERE escrow_id = ?",
                Integer.class, f.escrow());
    }

    private static <T> CompletableFuture<T> async(CountDownLatch start, Supplier<T> action) {
        return CompletableFuture.supplyAsync(() -> { await(start); return action.get(); });
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test synchronization timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Fixture fixture() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Brand', 'K', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, price_max_cents) "
                + "VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date)
                VALUES (?, ?, 'Freezing', 'ACTIVE', 20000, 20000, current_date - 2, current_date + 2) RETURNING id
                """, Long.class, brand, creator);
        long escrow = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 20000, 'test-only', 'HELD', now()) RETURNING id", Long.class, campaign, creator);
        long proof = proofs.submit(campaign, "https://example.com/post");
        return new Fixture(brand, creator, campaign, escrow, proof);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long creator, long campaign, long escrow, long submission) {}
}
