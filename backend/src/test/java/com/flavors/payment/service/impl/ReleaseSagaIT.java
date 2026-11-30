package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.dto.ProofReviewResponse;
import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.enums.ReleaseAuthorizationSource;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.support.LockChoreography;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Saga S3, approve to release (EEC-95 P2b): campaign authorizes the release in the review's transaction (irrevocably) and
 * commands payment; payment executes the command into a release operation. The pieces are real (campaign's review
 * service, the outbox, the consumers, payment's escrow), the broker is {@code InProcessBus}. Design tests T9, T11 (the
 * campaign-side half), T12 and T13, plus the idempotency, rollback and conflict cases the old direct-call suite had.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class ReleaseSagaIT {

    @Autowired ProofReviewService reviews;
    @Autowired EscrowReleaseOperationRepository operations;
    @Autowired InProcessBus bus;
    @Autowired OutboxWriter outbox;
    @Autowired JdbcTemplate jdbc;
    @Autowired AdminCampaignService adminCampaigns;
    @Autowired TransactionTemplate tx;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain(); // messages left behind by other tests must not leak into this one
    }

    @Test
    void approvalAuthorizesOnceCampaignSideAndPaymentExecutesItOnce() {
        Fixture f = fixture();
        var first = approve(f);
        assertThat(approve(f)).isEqualTo(first); // an identical retry returns the saved review and writes nothing new

        // Campaign decided, irrevocably, in the review's transaction; payment has not executed anything yet.
        assertThat(jdbc.queryForObject("SELECT release_source FROM campaign WHERE id = ?", String.class, f.campaign()))
                .isEqualTo("APPROVAL");
        assertThat(jdbc.queryForObject("SELECT release_review_id FROM campaign WHERE id = ?", Long.class, f.campaign()))
                .isEqualTo(first.id());
        assertThat(commands(f)).isEqualTo(1);
        assertThat(countOperations(f)).isZero();

        bus.drain();

        EscrowReleaseOperation operation = operations.findByEscrowId(f.escrow()).orElseThrow();
        assertThat(operation.getReviewId()).isEqualTo(first.id());
        assertThat(operation.getAuthorizationSource()).isEqualTo(ReleaseAuthorizationSource.APPROVAL);
        assertThat(operation.getOriginalAmountCents()).isEqualTo(20000);
        assertThat(operation.getFeeCents()).isEqualTo(3000);
        assertThat(operation.getCreatorNetCents()).isEqualTo(17000);
        assertThat(operation.getStatus()).isEqualTo(PayoutStatus.AUTHORIZED);
        assertThat(operation.getProviderRef()).isNull();
        assertThat(operation.getPaymentTransactionId()).isNull();
        assertThat(audits("ESCROW_RELEASE_AUTHORIZED", operation.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.release-authorized' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()))).isEqualTo(1);
        assertHeld(f);
    }

    @Test
    void theSameCommandDeliveredAgainOrReplayedByTheReviewChangesNothing() {
        Fixture f = fixture();
        approve(f);
        bus.drain();
        String commandId = jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = ? AND "
                + "payload->>'campaignId' = ?", String.class, AuthorizeReleaseV1.TYPE, Long.toString(f.campaign()));
        EscrowReleaseOperation operation = operations.findByEscrowId(f.escrow()).orElseThrow();

        bus.redeliver(commandId); // a lost acknowledgement: the inbox drops it
        approve(f);               // a replayed review: no second command, same deterministic id
        bus.drain();

        assertThat(countOperations(f)).isEqualTo(1);
        assertThat(operations.findByEscrowId(f.escrow()).orElseThrow().getAuthorizedAt())
                .isEqualTo(operation.getAuthorizedAt());
        assertThat(audits("ESCROW_RELEASE_AUTHORIZED", operation.getId())).isEqualTo(1);
        assertThat(commands(f)).isEqualTo(1);
        assertThat(bus.deadLetters()).isEmpty();
    }

    @Test
    void concurrentApprovalRequestsWriteOneCommandAndCreateOneOperation() throws Exception {
        Fixture f = fixture();
        CountDownLatch start = new CountDownLatch(1);
        var first = CompletableFuture.supplyAsync(() -> after(start, () -> approve(f)));
        var second = CompletableFuture.supplyAsync(() -> after(start, () -> approve(f)));
        start.countDown();

        assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(second.get(20, TimeUnit.SECONDS));
        bus.drain();

        assertThat(commands(f)).isEqualTo(1);
        assertThat(countOperations(f)).isEqualTo(1);
        assertHeld(f);
    }

    @Test
    void paymentRejectsAReleaseItCannotExecuteAndNothingMoves() {
        Fixture f = fixture();
        jdbc.update("UPDATE escrow_payment SET status = 'FROZEN' WHERE id = ?", f.escrow());

        approve(f); // campaign decides alone; whether the money can go is payment's call

        bus.drain();

        assertThat(countOperations(f)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM escrow_payment WHERE id = ?", String.class, f.escrow()))
                .isEqualTo("FROZEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.command-rejected' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()))).isEqualTo(1);
        // Campaign heard it: audited for operations, and nothing was undone.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'PAYMENT_COMMAND_REJECTED' "
                + "AND entity_type = 'campaign' AND entity_id = ?", Integer.class, f.campaign())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT release_authorized_at IS NOT NULL FROM campaign WHERE id = ?",
                Boolean.class, f.campaign())).isTrue();
    }

    @Test
    void aReleaseCommandThatArrivesBeforeTheHoldIsRetriedNotRejectedAndNotLost() {
        Fixture f = fixture();
        jdbc.update("UPDATE escrow_payment SET status = 'PENDING', held_at = NULL WHERE id = ?", f.escrow());
        approve(f);

        bus.deliverOutbox();

        // Payment parked it in a retry queue: no operation, no rejection, no loss.
        assertThat(countOperations(f)).isZero();
        assertThat(bus.parked()).hasSize(1);
        assertThat(bus.deadLetters()).isEmpty();
        jdbc.update("UPDATE escrow_payment SET status = 'HELD', held_at = now() WHERE id = ?", f.escrow());

        bus.drain();

        assertThat(countOperations(f)).isEqualTo(1);
        assertThat(bus.parked()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.command-rejected' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()))).isZero();
    }

    @Test
    void aStaleCommandIsAcknowledgedAndDropped() {
        Fixture f = fixture();
        jdbc.update("UPDATE escrow_payment SET last_campaign_version = 5 WHERE id = ?", f.escrow());

        // A command from the past (campaign version 3), as an out-of-order delivery would bring it.
        tx.executeWithoutResult(s -> outbox.write(AuthorizeReleaseV1.TYPE, 1, "campaign",
                Long.toString(f.campaign()), 3L, new AuthorizeReleaseV1(f.campaign(), f.submission(), null, "TIMER_C",
                        20000, Instant.now(), 3)));
        bus.drain();

        assertThat(countOperations(f)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'PAYMENT_COMMAND_STALE' "
                + "AND entity_id = ?", Integer.class, f.escrow())).isEqualTo(1);
        assertThat(bus.deadLetters()).isEmpty();
    }

    @Test
    void rollingBackAfterAuthorizationRollsBackTheReviewCommandAndAuditTogether() {
        Fixture f = fixture();
        tx.executeWithoutResult(s -> {
            approve(f);
            assertThat(commands(f)).isEqualTo(1);
            s.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM proof_review WHERE submission_id = ?", Integer.class,
                f.submission())).isZero();
        assertThat(commands(f)).isZero();
        assertThat(jdbc.queryForObject("SELECT release_authorized_at IS NULL FROM campaign WHERE id = ?",
                Boolean.class, f.campaign())).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = "
                + "'ESCROW_RELEASE_AUTHORIZATION_REQUESTED' AND entity_id = ?", Integer.class, f.campaign())).isZero();
        approve(f);
        bus.drain();
        assertThat(countOperations(f)).isEqualTo(1);
    }

    @Test // T11 (campaign-side half): once authorized, campaign refuses any other decision and writes no command
    void afterTheReleaseIsAuthorizedNoOtherDecisionIsPossible() {
        Fixture f = fixture();
        approve(f);
        jdbc.update("DELETE FROM proof_review WHERE submission_id = ?", f.submission()); // a different decision is a new row

        for (var decision : List.of(ProofReviewDecision.REJECTED, ProofReviewDecision.CORRECTIONS_REQUESTED,
                ProofReviewDecision.APPROVED)) {
            assertThatThrownBy(() -> reviews.review(f.brand(), f.campaign(), f.submission(),
                    new ProofReviewRequest(decision, "Changed mind")))
                    .isInstanceOf(DeliveryProofConflictException.class);
        }
        assertThat(commands(f)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.cmd.freeze-escrow' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()))).isZero();
        assertThat(jdbc.queryForObject("SELECT correction_rounds_used FROM campaign WHERE id = ?", Integer.class,
                f.campaign())).isZero();
    }

    @Test
    void aRejectedOrSupersededProofCannotAuthorizeRelease() {
        Fixture rejected = fixture();
        long rejectedReview = legacyReview(rejected, "REJECTED");
        assertThatThrownBy(() -> approve(rejected)).isInstanceOf(DeliveryProofConflictException.class);
        assertThat(commands(rejected)).isZero();
        assertThat(rejectedReview).isPositive();

        Fixture stale = fixture();
        jdbc.update("UPDATE campaign SET correction_rounds_used = 1 WHERE id = ?", stale.campaign());
        jdbc.update("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 2, 'SUBMITTED', now())", stale.campaign());
        assertThatThrownBy(() -> approve(stale)).isInstanceOf(DeliveryProofConflictException.class);
        assertThat(commands(stale)).isZero();
        assertThat(countOperations(rejected) + countOperations(stale)).isZero();
    }

    @Test
    void aDifferentReleaseThatAlreadyExistsIsNotOverwrittenAndIsReportedToCampaign() {
        Fixture f = fixture();
        operations.saveAndFlush(new EscrowReleaseOperation(f.escrow(), f.submission(), null,
                ReleaseAuthorizationSource.TIMER_C, 20000, Instant.now()));

        approve(f);
        bus.drain();

        assertThat(countOperations(f)).isEqualTo(1);
        assertThat(operations.findByEscrowId(f.escrow()).orElseThrow().getAuthorizationSource())
                .isEqualTo(ReleaseAuthorizationSource.TIMER_C);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.command-rejected' "
                + "AND payload->>'reason' = 'DIFFERENT_RELEASE_EXISTS'", Integer.class)).isGreaterThanOrEqualTo(1);
        assertHeld(f);
    }

    @Test
    void anIdenticalApprovalRetryRepairsAnApprovalThatNeverAuthorizedItsRelease() {
        // An approval stored before release authorization lived on the campaign: the review exists, nothing else.
        Fixture f = fixture();
        legacyReview(f, "APPROVED");
        assertThat(jdbc.queryForObject("SELECT release_authorized_at IS NULL FROM campaign WHERE id = ?",
                Boolean.class, f.campaign())).isTrue();

        approve(f);
        bus.drain();
        approve(f);
        bus.drain();

        assertThat(commands(f)).isEqualTo(1);
        assertThat(countOperations(f)).isEqualTo(1);
        assertHeld(f);
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentRemovalAndApprovalReserveExactlyOneOperation(boolean removalFirst) throws Exception {
        Fixture f = fixture();
        long admin = user("ADMIN");
        jdbc.update("""
                INSERT INTO payment_transaction
                    (escrow_id, type, status, amount_cents, provider_ref, activation_outcome)
                VALUES (?, 'CHARGE', 'SUCCEEDED', 20000, ?, 'ACTIVATED')
                """, f.escrow(), "release-race-" + UUID.randomUUID());
        java.util.concurrent.Callable<Boolean> removal = () -> {
            try {
                adminCampaigns.remove(f.campaign(), admin, "Rules violation");
                return true;
            } catch (ResponseStatusException e) {
                assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                return false;
            }
        };
        java.util.concurrent.Callable<Boolean> approval = () -> {
            try {
                approve(f);
                return true;
            } catch (DeliveryProofConflictException e) {
                return false;
            }
        };

        try (LockChoreography race = new LockChoreography(jdbc, tx, "campaign", f.campaign())) {
            var first = race.queue(removalFirst ? removal : approval);
            var second = race.queue(removalFirst ? approval : removal);
            race.open();
            assertThat(first.get(20, TimeUnit.SECONDS)).isTrue();
            assertThat(second.get(20, TimeUnit.SECONDS)).isFalse();
        }
        bus.drain();

        int refundCommands = jdbc.queryForObject("""
                SELECT count(*) FROM outbox
                WHERE type = ? AND payload->>'campaignId' = ?
                """, Integer.class, RefundEscrowV1.TYPE, Long.toString(f.campaign()));
        var refundOperations = jdbc.queryForList(
                "SELECT reason FROM escrow_refund_operation WHERE escrow_id = ?", String.class, f.escrow());
        if (removalFirst) {
            assertThat(refundCommands).isEqualTo(1);
            assertThat(refundOperations).containsExactly("REMOVED_BY_ADMIN");
            assertThat(commands(f)).isZero();
            assertThat(countOperations(f)).isZero();
            assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign()))
                    .isEqualTo("REMOVED");
        } else {
            assertThat(refundCommands).isZero();
            assertThat(refundOperations).isEmpty();
            assertThat(commands(f)).isEqualTo(1);
            assertThat(countOperations(f)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT release_authorized_at IS NOT NULL FROM campaign WHERE id = ?",
                    Boolean.class, f.campaign())).isTrue();
        }
    }

    private ProofReviewResponse approve(Fixture f) {
        return reviews.review(f.brand(), f.campaign(), f.submission(), new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
    }

    private long legacyReview(Fixture f, String decision) {
        long id = jdbc.queryForObject("""
                INSERT INTO proof_review (submission_id, decision, reason, decided_by)
                VALUES (?, ?, CASE WHEN ? = 'REJECTED' THEN 'Missing delivery' END, ?) RETURNING id
                """, Long.class, f.submission(), decision, decision, f.brand());
        jdbc.update("UPDATE campaign SET proof_review_deadline = null WHERE id = ?", f.campaign());
        return id;
    }

    private int commands(Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.cmd.authorize-release' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()));
    }

    private int countOperations(Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM escrow_release_operation WHERE escrow_id = ?", Integer.class, f.escrow());
    }

    private int audits(String action, long entityId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_id = ?", Integer.class,
                action, entityId);
    }

    private void assertHeld(Fixture f) {
        assertThat(jdbc.queryForObject("SELECT status FROM escrow_payment WHERE id = ?", String.class, f.escrow()))
                .isEqualTo("HELD");
        assertThat(jdbc.queryForObject("SELECT released_at IS NULL FROM escrow_payment WHERE id = ?", Boolean.class,
                f.escrow())).isTrue();
    }

    private static <T> T after(CountDownLatch latch, java.util.function.Supplier<T> action) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Start timed out");
            }
            return action.get();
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
                    start_date, last_posting_date, proof_review_deadline)
                VALUES (?, ?, 'Authorization', 'PROOF_SUBMITTED', 20000, 20000, current_date, current_date,
                    now() + interval '5 days') RETURNING id
                """, Long.class, brand, creator);
        long escrow = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 20000, 'test-collection', 'HELD', now()) RETURNING id", Long.class, campaign, creator);
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, campaign);
        jdbc.update("UPDATE campaign SET current_submission_id = ?, current_submission_round = 1 WHERE id = ?",
                submission, campaign);
        return new Fixture(brand, campaign, escrow, submission);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long campaign, long escrow, long submission) {
    }
}
