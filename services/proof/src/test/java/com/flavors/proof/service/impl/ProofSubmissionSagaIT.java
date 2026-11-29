package com.flavors.proof.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.FakeCampaignConfiguration.FakeCampaign;
import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.CampaignUnavailableException;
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
 * The interim partial saga of the final submission (EEC-95 P2a): proof commits SUBMITTED, then asks campaign to accept.
 * Campaign is a separate service here (a fake with its own transactions), so every outcome of the call is real.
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
    UnacceptedSubmissionAuditor auditor;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void resetFake() {
        campaign.reset();
    }

    @Test
    void successProofIsSubmittedAndCampaignAcceptedItOnce() {
        Fixture f = newFixture();

        DeliveryProofResponse response = proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());

        assertThat(response.campaignStatus()).isEqualTo(CampaignStatus.PROOF_SUBMITTED);
        assertThat(response.reviewDeadline()).isNotNull();
        assertThat(submissionStatus(f)).isEqualTo("SUBMITTED");
        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(campaign.acceptCalls()).containsExactly(f.campaignId() + ":1");
    }

    @Test
    void campaignUnreachableGivesA503AndAResubmitReplaysTheSameCallSafely() {
        Fixture f = newFixture();
        campaign.failNextAcceptsBeforeApplying(1);

        assertThatThrownBy(() -> proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of()))
                .isInstanceOf(CampaignUnavailableException.class);
        // The evidence is final on this side; campaign has not heard of it.
        assertThat(submissionStatus(f)).isEqualTo("SUBMITTED");
        assertThat(campaignStatus(f)).isEqualTo("ACTIVE");
        // The gap is visible to the auditor, and a draft edit is refused while the send is pending.
        assertThat(auditor.findUnaccepted(Instant.now().plusSeconds(60)))
                .extracting(UnacceptedSubmissionAuditor.Unaccepted::campaignId).contains(f.campaignId());
        assertThatThrownBy(() -> proofs.saveDraft(f.creatorId(), f.campaignId(), LINKS, List.of()))
                .isInstanceOf(DeliveryProofConflictException.class)
                .hasMessageContaining("waiting for confirmation");

        DeliveryProofResponse replayed = proofs.submit(f.creatorId(), f.campaignId(),
                new ProofDraftRequest(List.of("https://example.com/ignored-on-replay"), null), List.of());

        assertThat(replayed.campaignStatus()).isEqualTo(CampaignStatus.PROOF_SUBMITTED);
        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(count("SELECT count(*) FROM proof_submission WHERE campaign_id = ?", f)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM proof_link l JOIN proof_submission s ON s.id = l.submission_id "
                + "WHERE s.campaign_id = ? AND l.url = 'https://example.com/post'", f)).isEqualTo(1);
        assertThat(auditor.findUnaccepted(Instant.now().plusSeconds(60)))
                .extracting(UnacceptedSubmissionAuditor.Unaccepted::campaignId).doesNotContain(f.campaignId());
        assertThat(campaign.acceptCalls()).containsExactly(f.campaignId() + ":1", f.campaignId() + ":1");
    }

    @Test
    void aLostAnswerAfterCampaignAcceptedIsReplayedWithoutChangingAnythingTwice() {
        Fixture f = newFixture();
        campaign.failNextAcceptsAfterApplying(1);

        assertThatThrownBy(() -> proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of()))
                .isInstanceOf(CampaignUnavailableException.class);
        Instant deadlineAfterFirstCall = deadline(f);
        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");

        // Campaign is already PROOF_SUBMITTED, so the creator's page shows the proof and the resubmit is a conflict
        // (the same answer as a double click had in the monolith); nothing is changed a second time.
        assertThatThrownBy(() -> proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of()))
                .isInstanceOf(DeliveryProofConflictException.class);
        assertThat(deadline(f)).isEqualTo(deadlineAfterFirstCall);
        assertThat(count("SELECT count(*) FROM proof_submission WHERE campaign_id = ? AND status = 'SUBMITTED'", f))
                .isEqualTo(1);
    }

    @Test
    void campaignRejectsBecauseItMovedOnAndProofCompensatesBackToADraft() {
        Fixture f = newFixture();
        // The brand cancels between the creator's page load and the send: campaign no longer accepts proof.
        campaign.beforeAccept(() -> jdbc.update("UPDATE campaign SET status = 'CANCELLED' WHERE id = ?", f.campaignId()));

        assertThatThrownBy(() -> proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of()))
                .isInstanceOf(DeliveryProofConflictException.class)
                .hasMessageContaining("no longer accepts proof");

        // No SUBMITTED proof exists for a campaign that never accepted it; the evidence is kept as a draft.
        assertThat(count("SELECT count(*) FROM proof_submission WHERE campaign_id = ? AND status = 'SUBMITTED'", f))
                .isZero();
        assertThat(submissionStatus(f)).isEqualTo("DRAFT");
        assertThat(count("SELECT count(*) FROM proof_link l JOIN proof_submission s ON s.id = l.submission_id "
                + "WHERE s.campaign_id = ?", f)).isEqualTo(1);
        assertThat(campaignStatus(f)).isEqualTo("CANCELLED");
        assertThat(count("SELECT count(*) FROM audit_log a JOIN proof_submission s ON s.id = a.entity_id "
                + "WHERE a.action = 'PROOF_SUBMISSION_REVERTED' AND s.campaign_id = ?", f)).isEqualTo(1);
    }

    @Test
    void aDuplicateAcceptCallIsIdempotentAtCampaign() {
        Fixture f = newFixture();
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        Instant deadline = deadline(f);

        // The very call the proof service makes, repeated (a retry whose first answer was lost).
        var again = campaign.acceptProofSubmission(f.campaignId(), 1, Instant.now().plusSeconds(30),
                Instant.now().plusSeconds(99_999));

        assertThat(again.status()).isEqualTo(CampaignStatus.PROOF_SUBMITTED);
        assertThat(deadline(f)).isEqualTo(deadline);
    }

    @Test
    void theAuditorIgnoresAcceptedProofAndProofOfAnEarlierRound() {
        Fixture f = newFixture();
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        // Brand asks for corrections: the open round is now 2, the SUBMITTED round-1 proof is history.
        jdbc.update("UPDATE campaign SET status = 'CORRECTIONS_REQUESTED', correction_rounds_used = 1 WHERE id = ?",
                f.campaignId());

        assertThat(auditor.findUnaccepted(Instant.now().plusSeconds(60)))
                .extracting(UnacceptedSubmissionAuditor.Unaccepted::campaignId).doesNotContain(f.campaignId());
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
