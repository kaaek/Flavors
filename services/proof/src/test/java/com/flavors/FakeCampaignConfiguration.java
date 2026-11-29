package com.flavors;

import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.contracts.events.v1.CampaignProofSubmissionAcceptedV1;
import com.flavors.contracts.events.v1.CampaignProofSubmissionRefusedV1;
import com.flavors.contracts.events.v1.ProofSubmissionSubmittedV1;
import com.flavors.exception.DeliveryProofNotFoundException;
import com.flavors.platform.messaging.EventConsumer;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.EventCodec;
import com.flavors.platform.outbox.OutboxWriter;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stands in for the campaign service in the proof service's integration tests. It answers reads from the {@code campaign}
 * table of the shared schema, and it is an event consumer with the same rules as the monolith's
 * {@code CampaignEventHandlers.onProofSubmitted} (lock the row, accept or refuse, answer with an event). A RabbitMQ
 * stand-in, {@link InProcessBus}, carries the messages when a test calls {@code bus.drain()}: until then "campaign is
 * down" and the proof's event waits in the outbox.
 */
@TestConfiguration(proxyBeanMethods = false)
public class FakeCampaignConfiguration {

    @Bean
    @Primary
    FakeCampaign fakeCampaign(JdbcTemplate jdbc) {
        return new FakeCampaign(jdbc);
    }

    @Bean
    @Primary
    InProcessBus inProcessBus(JdbcTemplate jdbc, JsonMapper json, EventCodec codec, PlatformTransactionManager tm,
                              ObjectProvider<EventConsumer> consumers) {
        return new InProcessBus(jdbc, json, codec, tm, consumers);
    }

    /** The campaign service's consumer of proof's event. */
    @Bean
    EventConsumer fakeCampaignConsumer(EventConsumer.Factory factory, FakeCampaign campaign, JdbcTemplate jdbc,
                                       OutboxWriter outbox) {
        return factory.forQueue("fake-campaign.events-in", ProofSubmissionSubmittedV1.TYPE)
                .on(ProofSubmissionSubmittedV1.TYPE, ProofSubmissionSubmittedV1.class,
                        event -> campaign.onProofSubmitted(event.payload(), jdbc, outbox))
                .build();
    }

    public static class FakeCampaign implements CampaignFacade {

        private final JdbcTemplate jdbc;
        private final List<String> received = new CopyOnWriteArrayList<>();
        private volatile Runnable beforeDecision;

        FakeCampaign(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        /** One entry per submission event received: {@code campaignId:round}. */
        public List<String> received() {
            return received;
        }

        /** Runs once, just before the next submission is decided: "the campaign moved on meanwhile". */
        public void beforeDecision(Runnable action) {
            beforeDecision = action;
        }

        public void reset() {
            beforeDecision = null;
            received.clear();
        }

        void onProofSubmitted(ProofSubmissionSubmittedV1 submitted, JdbcTemplate db, OutboxWriter outbox) {
            received.add(submitted.campaignId() + ":" + submitted.round());
            Runnable hook = beforeDecision;
            if (hook != null) {
                beforeDecision = null;
                hook.run();
            }
            // The row lock the monolith takes (SELECT ... FOR UPDATE), then the same decision.
            Map<String, Object> row = db.queryForMap(
                    "SELECT status, correction_rounds_used + 1 AS round FROM campaign WHERE id = ? FOR UPDATE",
                    submitted.campaignId());
            String current = (String) row.get("status");
            boolean sameRound = ((Number) row.get("round")).intValue() == submitted.round();
            boolean accepting = current.equals("ACTIVE") || current.equals("CORRECTIONS_REQUESTED");
            if (accepting && sameRound) {
                Instant now = Instant.now();
                Instant deadline = now.plus(Duration.ofDays(5));
                db.update("UPDATE campaign SET status = 'PROOF_SUBMITTED', proof_review_deadline = ?, updated_at = ?, "
                                + "current_submission_id = ?, current_submission_round = ?, state_version = state_version + 1 "
                                + "WHERE id = ?", Timestamp.from(deadline), Timestamp.from(now),
                        submitted.submissionId(), submitted.round(), submitted.campaignId());
                outbox.write(CampaignProofSubmissionAcceptedV1.TYPE, 1, "campaign",
                        String.valueOf(submitted.campaignId()), null, new CampaignProofSubmissionAcceptedV1(
                                submitted.campaignId(), submitted.submissionId(), submitted.round(), deadline));
            } else if (!(current.equals("PROOF_SUBMITTED") && sameRound)) {
                outbox.write(CampaignProofSubmissionRefusedV1.TYPE, 1, "campaign",
                        String.valueOf(submitted.campaignId()), null, new CampaignProofSubmissionRefusedV1(
                                submitted.campaignId(), submitted.submissionId(), submitted.round(),
                                "The campaign no longer accepts proof for round " + submitted.round()
                                        + " (it is " + current + ")."));
            }
        }

        @Override
        public ProofCampaign proofCampaignForCreator(long creatorId, long campaignId) {
            ProofCampaign campaign = proofCampaign(campaignId);
            if (!campaign.visibleToCreator(creatorId)) {
                throw new DeliveryProofNotFoundException();
            }
            return campaign;
        }

        @Override
        public ProofCampaign proofCampaignForBrand(long brandId, long campaignId) {
            ProofCampaign campaign = proofCampaign(campaignId);
            if (campaign.brandId() == null || campaign.brandId() != brandId) {
                throw new DeliveryProofNotFoundException();
            }
            return campaign;
        }

        @Override
        public ProofCampaign proofCampaign(long campaignId) {
            List<ProofCampaign> found = jdbc.query("""
                    SELECT id, name, status, brand_id, creator_id, correction_rounds_used + 1 AS round,
                           proof_review_deadline, screenshots_required
                    FROM campaign WHERE id = ?
                    """, (rs, row) -> new ProofCampaign(rs.getLong("id"), rs.getString("name"),
                    CampaignStatus.valueOf(rs.getString("status")), rs.getLong("brand_id"),
                    rs.getObject("creator_id") == null ? null : rs.getLong("creator_id"), rs.getInt("round"),
                    rs.getTimestamp("proof_review_deadline") == null ? null
                            : rs.getTimestamp("proof_review_deadline").toInstant(),
                    rs.getBoolean("screenshots_required")), campaignId);
            return found.stream().findFirst().orElseThrow(DeliveryProofNotFoundException::new);
        }
    }
}
