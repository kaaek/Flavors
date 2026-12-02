package com.flavors.campaign.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.events.v1.CampaignProofSubmissionAcceptedV1;
import com.flavors.contracts.events.v1.CampaignProofSubmissionRefusedV1;
import com.flavors.contracts.events.v1.PaymentCommandRejectedV1;
import com.flavors.contracts.events.v1.PaymentPayoutConfirmedV1;
import com.flavors.contracts.events.v1.ProofSubmissionSubmittedV1;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.OutboxWriter;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Saga S2, the campaign side: the proof service's {@code proof.submission-submitted} event reaches campaign's consumer,
 * which decides under the campaign row lock and answers with an event. The proof service's side (storing, compensating)
 * is tested in {@code services/proof}.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class CampaignEventHandlersIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired OutboxWriter outbox;
    @Autowired TransactionTemplate tx;
    @Autowired InProcessBus bus;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    @Test
    void anActiveCampaignAcceptsTheProofStartsTimerCAndTellsProof() {
        Fixture f = campaign("ACTIVE", 0);
        long versionBefore = version(f);
        Instant before = Instant.now();

        send(f, 1);
        bus.drain();

        assertThat(status(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(jdbc.queryForObject("SELECT current_submission_id FROM campaign WHERE id = ?", Long.class,
                f.campaignId())).isEqualTo(f.submissionId());
        assertThat(jdbc.queryForObject("SELECT current_submission_round FROM campaign WHERE id = ?", Integer.class,
                f.campaignId())).isEqualTo(1);
        // Timer C starts at campaign's acceptance, five days out.
        Instant deadline = jdbc.queryForObject("SELECT proof_review_deadline FROM campaign WHERE id = ?",
                Instant.class, f.campaignId());
        assertThat(deadline).isBetween(before.plus(Duration.ofDays(5)).minusSeconds(1),
                Instant.now().plus(Duration.ofDays(5)).plusSeconds(1));
        assertThat(version(f)).isEqualTo(versionBefore + 1);
        assertThat(events(f, CampaignProofSubmissionAcceptedV1.TYPE)).isEqualTo(1);
        assertThat(events(f, CampaignProofSubmissionRefusedV1.TYPE)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'PROOF_SUBMISSION_ACCEPTED' "
                + "AND entity_id = ?", Integer.class, f.campaignId())).isEqualTo(1);
        // The accepted event carries the campaign's version, so a consumer can order it.
        assertThat(jdbc.queryForObject("SELECT state_version FROM outbox WHERE type = ? AND aggregate_id = ?",
                Long.class, CampaignProofSubmissionAcceptedV1.TYPE, String.valueOf(f.campaignId())))
                .isEqualTo(versionBefore + 1);
    }

    @Test
    void aCorrectionRoundIsAcceptedAtItsOwnRound() {
        Fixture f = campaign("CORRECTIONS_REQUESTED", 1);

        send(f, 1); // the old round
        bus.drain();
        assertThat(status(f)).isEqualTo("CORRECTIONS_REQUESTED");
        assertThat(events(f, CampaignProofSubmissionRefusedV1.TYPE)).isEqualTo(1);

        send(f, 2);
        bus.drain();
        assertThat(status(f)).isEqualTo("PROOF_SUBMITTED");
    }

    @Test
    void aCampaignThatMovedOnRefusesAndStaysAsItWas() {
        for (String state : new String[] {"CANCELLED", "EXPIRED", "DISPUTED", "COMPLETED", "AWAITING_PAYMENT"}) {
            Fixture f = campaign(state, 0);

            send(f, 1);
            bus.drain();

            assertThat(status(f)).isEqualTo(state);
            assertThat(jdbc.queryForObject("SELECT proof_review_deadline FROM campaign WHERE id = ?", Instant.class,
                    f.campaignId())).isNull();
            assertThat(events(f, CampaignProofSubmissionRefusedV1.TYPE)).isEqualTo(1);
            assertThat(events(f, CampaignProofSubmissionAcceptedV1.TYPE)).isZero();
            assertThat(jdbc.queryForObject("SELECT payload->>'reason' FROM outbox WHERE type = ? "
                    + "AND aggregate_id = ?", String.class, CampaignProofSubmissionRefusedV1.TYPE,
                    String.valueOf(f.campaignId()))).contains(state);
        }
    }

    @Test
    void anUnknownCampaignIsRefusedToo() {
        Fixture f = campaign("ACTIVE", 0);
        long missing = f.campaignId() + 100_000;

        tx.executeWithoutResult(s -> outbox.write(ProofSubmissionSubmittedV1.TYPE, 1, "proof_submission", "1", null,
                new ProofSubmissionSubmittedV1(missing, 1, 1, f.creatorId(), Instant.now())));
        bus.drain();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                Integer.class, CampaignProofSubmissionRefusedV1.TYPE, String.valueOf(missing))).isEqualTo(1);
    }

    @Test
    void theSameMessageDeliveredTwiceAndTheSameSubmissionUnderANewIdChangeNothingTwice() {
        Fixture f = campaign("ACTIVE", 0);
        send(f, 1);
        bus.drain();
        Instant deadline = jdbc.queryForObject("SELECT proof_review_deadline FROM campaign WHERE id = ?",
                Instant.class, f.campaignId());
        long version = version(f);
        String firstId = jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = ? AND "
                + "payload->>'campaignId' = ?", String.class, ProofSubmissionSubmittedV1.TYPE,
                String.valueOf(f.campaignId()));

        bus.redeliver(firstId);          // a lost acknowledgement: the inbox drops it
        send(f, 1);                      // proof sends the same submission again, under another message id
        bus.drain();

        assertThat(status(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(jdbc.queryForObject("SELECT proof_review_deadline FROM campaign WHERE id = ?", Instant.class,
                f.campaignId())).isEqualTo(deadline);
        assertThat(version(f)).isEqualTo(version);
        assertThat(events(f, CampaignProofSubmissionAcceptedV1.TYPE)).isEqualTo(1);
        assertThat(events(f, CampaignProofSubmissionRefusedV1.TYPE)).isZero();
        assertThat(bus.deadLetters()).isEmpty();
    }

    // ---- saga S4: payment.payout-confirmed completes the campaign, once (T16) --------------------------------------------

    @Test
    void aConfirmedPayoutCompletesAnAuthorizedCampaignOnceEvenWhenDeliveredTwiceOrAgainLater() {
        Fixture f = campaign("PROOF_SUBMITTED", 0);
        jdbc.update("UPDATE campaign SET release_authorized_at = now(), release_source = 'TIMER_C', "
                + "release_submission_id = ?, current_submission_id = ?, current_submission_round = 1 WHERE id = ?",
                f.submissionId(), f.submissionId(), f.campaignId());
        long version = version(f);

        confirmed(f, 11);
        bus.drain();
        confirmed(f, 11); // the same fact again under another message id (a second event for the same operation)
        String firstId = jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = ? AND "
                + "payload->>'campaignId' = ? ORDER BY seq LIMIT 1", String.class, PaymentPayoutConfirmedV1.TYPE,
                String.valueOf(f.campaignId()));
        bus.redeliver(firstId); // and a redelivery of the first
        bus.drain();

        assertThat(status(f)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT money_outcome FROM campaign WHERE id = ?", String.class, f.campaignId()))
                .isEqualTo("RELEASED");
        assertThat(version(f)).isEqualTo(version + 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'CAMPAIGN_COMPLETED' "
                + "AND entity_id = ?", Integer.class, f.campaignId())).isEqualTo(1);
        // Both sides are told once, although the fact was delivered three times (FR-F18.1).
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification WHERE campaign_id = ? "
                + "AND type = 'PAYMENT_RELEASED'", Integer.class, f.campaignId())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification WHERE campaign_id = ? "
                + "AND type = 'PAYMENT_RELEASED' AND user_id = ?", Integer.class, f.campaignId(), f.creatorId()))
                .isEqualTo(1);
        assertThat(bus.deadLetters()).isEmpty();
    }

    @Test
    void aConfirmedPayoutThatCampaignCannotApplyIsParkedWithAnAlertAndChangesNothing() {
        Fixture noAuthorization = campaign("PROOF_SUBMITTED", 0);
        Fixture cancelled = campaign("CANCELLED", 0);

        confirmed(noAuthorization, 11);
        confirmed(cancelled, 12);
        bus.drain();

        assertThat(status(noAuthorization)).isEqualTo("PROOF_SUBMITTED");
        assertThat(status(cancelled)).isEqualTo("CANCELLED");
        // Retried with backoff, then in the dead-letter queue where operations are alerted; the money is never undone.
        assertThat(bus.deadLetters()).hasSize(2);
    }

    @Test
    void aRejectedCommandIsAuditedForOperationsAndNothingIsUndone() {
        Fixture f = campaign("PROOF_SUBMITTED", 0);
        tx.executeWithoutResult(s -> outbox.write(PaymentCommandRejectedV1.TYPE, 1, "campaign",
                String.valueOf(f.campaignId()), null, new PaymentCommandRejectedV1(f.campaignId(), UUID.randomUUID().toString(),
                        "payment.cmd.authorize-release", "ESCROW_NOT_HELD:FROZEN")));
        bus.drain();

        assertThat(status(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'PAYMENT_COMMAND_REJECTED' "
                + "AND entity_id = ?", Integer.class, f.campaignId())).isEqualTo(1);
    }

    private void confirmed(Fixture f, long operationId) {
        tx.executeWithoutResult(s -> outbox.write(PaymentPayoutConfirmedV1.TYPE, 1, "escrow_payment", "1", null,
                new PaymentPayoutConfirmedV1(f.campaignId(), 1, operationId, "FULL_RELEASE", 3000, 17000, Instant.now())));
    }

    private void send(Fixture f, int round) {
        tx.executeWithoutResult(s -> outbox.write(ProofSubmissionSubmittedV1.TYPE, 1, "proof_submission",
                String.valueOf(f.submissionId()), null,
                new ProofSubmissionSubmittedV1(f.campaignId(), f.submissionId(), round, f.creatorId(), Instant.now())));
    }

    private String status(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaignId());
    }

    private long version(Fixture f) {
        return jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaignId());
    }

    private int events(Fixture f, String type) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                Integer.class, type, String.valueOf(f.campaignId()));
    }

    private record Fixture(long campaignId, long creatorId, long submissionId) {
    }

    private Fixture campaign(String status, int correctionRoundsUsed) {
        long brandId = user("BRAND");
        long creatorId = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'B', 'K', '1')",
                brandId);
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents) VALUES (?, 'C', 'Food', 'Beirut', 10000, 30000)
                """, creatorId);
        long campaignId = jdbc.queryForObject("""
                INSERT INTO campaign
                    (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                     start_date, last_posting_date, correction_rounds_used)
                VALUES (?, ?, 'Saga S2', ?, 20000, 20000, current_date - 2, current_date + 2, ?)
                RETURNING id
                """, Long.class, brandId, creatorId, status, correctionRoundsUsed);
        long submissionId = jdbc.queryForObject("""
                INSERT INTO proof_submission (campaign_id, round, status, submitted_at)
                VALUES (?, ?, 'SUBMITTED', now()) RETURNING id
                """, Long.class, campaignId, correctionRoundsUsed + 1);
        return new Fixture(campaignId, creatorId, submissionId);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) "
                + "RETURNING id", Long.class, UUID.randomUUID() + "@example.com", role);
    }
}
