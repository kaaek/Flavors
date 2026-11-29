package com.flavors.proof.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.FakeCampaignConfiguration.FakeCampaign;
import com.flavors.TestcontainersConfiguration;
import com.flavors.platform.messaging.testing.ContractCatalog;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.proof.dto.ProofDraftRequest;
import com.flavors.proof.service.DeliveryProofService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * EEC-95 P2c, proof-submit replay and compensation (design S2, R10, R15; the proof-side half of T13 and T18).
 *
 * <p>The creator's click must produce exactly one submission and one event even when it is repeated at the same moment
 * (a double click, a retrying client); and whatever the broker does afterwards, every message campaign and proof exchange
 * in this saga (the submission, campaign's acceptance or refusal, proof's compensation) takes effect once: replayed in
 * order, replayed newest first, or delivered again after the saga is over.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class ProofSubmissionReplayIT {

    private static final ProofDraftRequest LINKS = new ProofDraftRequest(List.of("https://example.com/post"), null);

    @Autowired DeliveryProofService proofs;
    @Autowired FakeCampaign campaign;
    @Autowired InProcessBus bus;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void settle() {
        campaign.reset();
        bus.reset();
        bus.drain();
    }

    @Test // R15 half: two requests for the same round at the same instant send it once
    void twoSimultaneousSubmitsOfOneRoundMakeOneSubmissionOneEventAndOneAcceptance() throws Exception {
        Fixture f = newFixture();
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Object>> calls = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            calls.add(CompletableFuture.supplyAsync(() -> {
                await(start);
                try {
                    return proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
                } catch (RuntimeException conflict) {
                    return conflict; // the loser may be told the round was already sent: that is fine, not a second send
                }
            }));
        }
        start.countDown();
        for (var call : calls) {
            call.get(30, TimeUnit.SECONDS);
        }
        bus.drain();

        assertThat(count("SELECT count(*) FROM proof_submission WHERE campaign_id = ? AND status = 'SUBMITTED'", f))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM proof_submission WHERE campaign_id = ?", f)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox WHERE type = 'proof.submission-submitted' "
                + "AND payload->>'campaignId' = ?::text", f)).isEqualTo(1);
        assertThat(campaign.received()).containsExactly(f.campaignId() + ":1");
        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(bus.deadLetters()).isEmpty();
    }

    @Test // R10: the accepted saga, then every message again in order and newest first
    void anAcceptedSubmissionIsNotChangedByReplayingEveryMessage() {
        Fixture f = newFixture();
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        bus.drain();
        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");

        assertReplayChangesNothing(f);
    }

    @Test // R10, R15: the compensated saga (campaign moved on, proof reverted to a draft), then every message again
    void aCompensatedSubmissionIsNotChangedByReplayingEveryMessage() {
        Fixture f = newFixture();
        campaign.beforeDecision(() -> jdbc.update("UPDATE campaign SET status = 'CANCELLED' WHERE id = ?", f.campaignId()));
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        bus.drain();
        assertThat(submissionStatus(f)).isEqualTo("DRAFT");

        assertReplayChangesNothing(f);
        assertThat(submissionStatus(f)).isEqualTo("DRAFT");
    }

    @Test // compensation then a fresh send: the old refusal replayed later must not undo the new acceptance
    void aRefusalReplayedAfterTheCreatorSentAgainAndWasAcceptedDoesNotRevertTheNewSubmission() {
        Fixture f = newFixture();
        campaign.beforeDecision(() -> jdbc.update("UPDATE campaign SET status = 'CANCELLED' WHERE id = ?", f.campaignId()));
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        bus.drain();
        assertThat(submissionStatus(f)).isEqualTo("DRAFT");
        String refusal = jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = "
                + "'campaign.proof-submission-refused' AND payload->>'campaignId' = ?::text", String.class,
                f.campaignId());

        // Campaign accepts proof again (for the demo: the cancellation was lifted) and the creator sends the same draft.
        jdbc.update("UPDATE campaign SET status = 'ACTIVE' WHERE id = ?", f.campaignId());
        proofs.submit(f.creatorId(), f.campaignId(), LINKS, List.of());
        bus.drain();
        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(submissionStatus(f)).isEqualTo("SUBMITTED");

        bus.redeliver(refusal); // the very same refusal, late: the inbox has it
        bus.drain();

        assertThat(submissionStatus(f)).isEqualTo("SUBMITTED");
        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
        assertThat(count("SELECT count(*) FROM audit_log a JOIN proof_submission s ON s.id = a.entity_id "
                + "WHERE a.action = 'PROOF_SUBMISSION_REVERTED' AND s.campaign_id = ?", f)).isEqualTo(1);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private void assertReplayChangesNothing(Fixture f) {
        // Producer-side contract on real rows: every message these services wrote is a valid v1 contract.
        for (var row : jdbc.queryForList("SELECT type, payload::text AS payload FROM outbox")) {
            var contract = ContractCatalog.forType((String) row.get("type"));
            assertThat((String) row.get("payload")).as(contract.messageType()).isNotBlank();
        }
        String before = snapshot(f);
        Set<String> ids = new LinkedHashSet<>();
        bus.delivered().forEach(m -> ids.add(m.getMessageProperties().getMessageId()));
        assertThat(ids).isNotEmpty();

        ids.forEach(bus::redeliver);
        bus.drain();
        assertThat(snapshot(f)).as("after replaying %d messages in order", ids.size()).isEqualTo(before);

        List<String> newestFirst = new ArrayList<>(ids);
        Collections.reverse(newestFirst);
        newestFirst.forEach(bus::redeliver);
        bus.drain();
        assertThat(snapshot(f)).as("after replaying %d messages newest first", ids.size()).isEqualTo(before);
        assertThat(bus.deadLetters()).isEmpty();
    }

    private String snapshot(Fixture f) {
        StringBuilder out = new StringBuilder();
        out.append(jdbc.queryForList("SELECT status, state_version, current_submission_id, current_submission_round, "
                + "proof_review_deadline FROM campaign WHERE id = ?", f.campaignId())).append('\n');
        out.append(jdbc.queryForList("SELECT round, status, submitted_at FROM proof_submission WHERE campaign_id = ? "
                + "ORDER BY id", f.campaignId())).append('\n');
        for (String table : List.of("audit_log", "outbox", "inbox", "proof_link", "proof_submission")) {
            out.append(table).append('=').append(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class))
                    .append('\n');
        }
        return out.toString();
    }

    private String submissionStatus(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM proof_submission WHERE campaign_id = ? ORDER BY id DESC LIMIT 1",
                String.class, f.campaignId());
    }

    private String campaignStatus(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaignId());
    }

    private int count(String sql, Fixture f) {
        return jdbc.queryForObject(sql, Integer.class, f.campaignId());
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
                """, Long.class, brandId, creatorId, "Replay " + UUID.randomUUID());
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
