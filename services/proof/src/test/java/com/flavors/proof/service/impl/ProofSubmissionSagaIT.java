package com.flavors.proof.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.FakeCampaignConfiguration.FakeCampaign;
import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.events.v1.CampaignProofSubmissionAcceptedV1;
import com.flavors.contracts.events.v1.CampaignProofSubmissionRefusedV1;
import com.flavors.contracts.events.v1.ProofSubmissionSubmittedV1;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.proof.enums.ProofSubmissionStatus;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.proof.dto.DeliveryProofResponse;
import com.flavors.proof.dto.ProofDraftRequest;
import com.flavors.proof.service.DeliveryProofService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Saga S2 (EEC-95 P2b): proof commits SUBMITTED together with a {@code proof.submission-submitted} outbox event, campaign
 * decides under its own lock and answers with an event, and proof compensates when campaign refuses. Campaign is a
 * separate service here (a fake consumer with its own transactions) and the broker is an in-process stand-in, so
 * "campaign is down" is simply the bus not delivering yet. This is the four-scenario suite of the interim call (success,
 * campaign unreachable then replay, campaign rejects then proof compensates, duplicate), ported to the event flow.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class ProofSubmissionSagaIT {

    private static final ProofDraftRequest LINKS = new ProofDraftRequest(List.of("https://example.com/post"), null);

    @Autowired
    DeliveryProofService proofs;

    @Autowired
    FakeCampaign campaign;

    @Autowired
    InProcessBus bus;

    @Autowired
    UnacceptedSubmissionAuditor auditor;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void resetFake() {
        campaign.reset();
        bus.reset();
        bus.drain(); // events left behind by other tests must not leak into this one
    }

    @Test
    void successProofIsSubmittedAndCampaignAcceptsItOnce() {
        Fixture f = newFixture();

        DeliveryProofResponse response = proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());

        // Proof is done and says so; campaign has not heard of it yet (the event is in the outbox).
        assertThat(submissionStatus(f)).isEqualTo("SUBMITTED");
        assertThat(response.submissions()).singleElement()
                .extracting(DeliveryProofResponse.Submission::status).isEqualTo(ProofSubmissionStatus.SUBMITTED);
        assertThat(campaignStatus(f)).isEqualTo("ACTIVE");
        assertThat(outboxRows(f, ProofSubmissionSubmittedV1.TYPE)).isEqualTo(1);

        bus.drain();

        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(deadline(f)).isNotNull();
        assertThat(proofs.getForCreator(f.creatorId(), f.campaignId()).campaignStatus())
                .isEqualTo(CampaignStatus.PROOF_SUBMITTED);
        assertThat(campaign.received()).containsExactly(f.campaignId() + ":1");
        assertThat(outboxRows(f, CampaignProofSubmissionAcceptedV1.TYPE)).isEqualTo(1);
        assertThat(bus.deadLetters()).isEmpty();
    }

    @Test
    void campaignUnreachableLosesNothingAndTheEventIsDeliveredWhenItIsBack() {
        Fixture f = newFixture();

        // Campaign is down: the creator's send still succeeds (no 503, nothing to retry).
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        assertThat(submissionStatus(f)).isEqualTo("SUBMITTED");
        assertThat(campaignStatus(f)).isEqualTo("ACTIVE");
        // The gap is visible to the auditor, and a draft edit is refused while the answer is pending.
        assertThat(auditor.findUnaccepted(Instant.now().plusSeconds(60)))
                .extracting(UnacceptedSubmissionAuditor.Unaccepted::campaignId).contains(f.campaignId());
        assertThatThrownBy(() -> proofs.saveDraft(f.creatorId(), f.campaignId(), LINKS, List.of()))
                .isInstanceOf(DeliveryProofConflictException.class)
                .hasMessageContaining("waiting for confirmation");

        // Sending again while campaign is down changes nothing: the same one event waits in the outbox.
        proofs.submit(f.creatorId(), f.campaignId(),
                new ProofDraftRequest(List.of("https://example.com/ignored-on-replay"), null), List.of());
        assertThat(outboxRows(f, ProofSubmissionSubmittedV1.TYPE)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM proof_submission WHERE campaign_id = ?", f)).isEqualTo(1);

        // Campaign is back: the event is delivered and accepted, with no help from the creator.
        bus.drain();

        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(count("SELECT count(*) FROM proof_link l JOIN proof_submission s ON s.id = l.submission_id "
                + "WHERE s.campaign_id = ? AND l.url = 'https://example.com/post'", f)).isEqualTo(1);
        assertThat(auditor.findUnaccepted(Instant.now().plusSeconds(60)))
                .extracting(UnacceptedSubmissionAuditor.Unaccepted::campaignId).doesNotContain(f.campaignId());
        assertThat(campaign.received()).containsExactly(f.campaignId() + ":1");
    }

    @Test
    void aFailingCampaignConsumerIsRetriedAndAcceptsTheProofLater() {
        Fixture f = newFixture();
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        // Campaign's handler throws once (its database blinked): the consumer parks the message in a retry queue.
        campaign.beforeDecision(() -> {
            throw new IllegalStateException("campaign database unavailable (test)");
        });

        bus.deliverOutbox();

        assertThat(campaignStatus(f)).isEqualTo("ACTIVE");
        assertThat(bus.parked()).hasSize(1);
        assertThat(bus.deadLetters()).isEmpty();

        bus.drain();

        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(bus.parked()).isEmpty();
    }

    @Test
    void aDuplicateDeliveryIsAppliedOnceAtCampaignAndAtProof() {
        Fixture f = newFixture();
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        bus.drain();
        Instant deadline = deadline(f);
        String submitted = jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                String.class, ProofSubmissionSubmittedV1.TYPE, String.valueOf(f.campaignId()));

        // The broker delivers the very same message again (a lost acknowledgement).
        bus.redeliver(submitted);
        bus.drain();

        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(deadline(f)).isEqualTo(deadline);
        assertThat(campaign.received()).hasSize(1);
        assertThat(outboxRows(f, CampaignProofSubmissionAcceptedV1.TYPE)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM proof_submission WHERE campaign_id = ? AND status = 'SUBMITTED'", f))
                .isEqualTo(1);
    }

    @Test
    void campaignRejectsBecauseItMovedOnAndProofCompensatesBackToADraft() {
        Fixture f = newFixture();
        // The brand cancels between the creator's page load and campaign reading the event: it no longer accepts proof.
        campaign.beforeDecision(() -> jdbc.update("UPDATE campaign SET status = 'CANCELLED' WHERE id = ?", f.campaignId()));
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        assertThat(submissionStatus(f)).isEqualTo("SUBMITTED");

        bus.drain();

        // No SUBMITTED proof exists for a campaign that never accepted it; the evidence is kept as a draft.
        assertThat(count("SELECT count(*) FROM proof_submission WHERE campaign_id = ? AND status = 'SUBMITTED'", f))
                .isZero();
        assertThat(submissionStatus(f)).isEqualTo("DRAFT");
        assertThat(count("SELECT count(*) FROM proof_link l JOIN proof_submission s ON s.id = l.submission_id "
                + "WHERE s.campaign_id = ?", f)).isEqualTo(1);
        assertThat(campaignStatus(f)).isEqualTo("CANCELLED");
        assertThat(count("SELECT count(*) FROM audit_log a JOIN proof_submission s ON s.id = a.entity_id "
                + "WHERE a.action = 'PROOF_SUBMISSION_REVERTED' AND s.campaign_id = ?", f)).isEqualTo(1);
        assertThat(outboxRows(f, CampaignProofSubmissionRefusedV1.TYPE)).isEqualTo(1);
        // The refusal is also delivered twice, and still changes nothing a second time.
        String refused = jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                String.class, CampaignProofSubmissionRefusedV1.TYPE, String.valueOf(f.campaignId()));
        bus.redeliver(refused);
        assertThat(count("SELECT count(*) FROM audit_log a JOIN proof_submission s ON s.id = a.entity_id "
                + "WHERE a.action = 'PROOF_SUBMISSION_REVERTED' AND s.campaign_id = ?", f)).isEqualTo(1);
    }

    @Test
    void theAuditorIgnoresAcceptedProofAndProofOfAnEarlierRound() {
        Fixture f = newFixture();
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        bus.drain();
        // Brand asks for corrections: the open round is now 2, the SUBMITTED round-1 proof is history.
        jdbc.update("UPDATE campaign SET status = 'CORRECTIONS_REQUESTED', correction_rounds_used = 1 WHERE id = ?",
                f.campaignId());

        assertThat(auditor.findUnaccepted(Instant.now().plusSeconds(60)))
                .extracting(UnacceptedSubmissionAuditor.Unaccepted::campaignId).doesNotContain(f.campaignId());
    }

    private int outboxRows(Fixture f, String type) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                Integer.class, type, String.valueOf(f.campaignId()));
    }

    private String submissionStatus(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM proof_submission WHERE campaign_id = ? ORDER BY id DESC LIMIT 1",
                String.class, f.campaignId());
    }

    private String campaignStatus(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaignId());
    }

    private Instant deadline(Fixture f) {
        return jdbc.queryForObject("SELECT proof_review_deadline FROM campaign WHERE id = ?", Instant.class,
                f.campaignId());
    }

    private int count(String sql, Fixture f) {
        return jdbc.queryForObject(sql, Integer.class, f.campaignId());
    }

    private Fixture newFixture() {
        long brandId = insertUser("BRAND");
        long creatorId = insertUser("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, ?, ?, ?)",
                brandId, "Karim's Kitchen", "Karim", "+9611234567");
        jdbc.update("""
                INSERT INTO creator_profile
                    (user_id, display_name, food_category, location, price_min_cents, price_max_cents)
                VALUES (?, 'Lara', 'Street food', 'Beirut', 10000, 30000)
                """, creatorId);
        Long campaignId = jdbc.queryForObject("""
                INSERT INTO campaign
                    (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                     start_date, last_posting_date)
                VALUES (?, ?, ?, 'ACTIVE', 20000, 20000, current_date - 2, current_date + 2)
                RETURNING id
                """, Long.class, brandId, creatorId, "Launch " + UUID.randomUUID());
        return new Fixture(creatorId, campaignId);
    }

    private long insertUser(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long creatorId, long campaignId) {
    }
}
