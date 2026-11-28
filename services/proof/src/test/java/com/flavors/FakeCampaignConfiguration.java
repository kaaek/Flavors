package com.flavors;

import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Stands in for the campaign service in the proof service's integration tests: it answers from the {@code campaign}
 * table of the shared schema, with the same rules as the monolith's {@code acceptProofSubmission}, and runs in its own
 * transactions, never the caller's, like a separate service. The switches make it fail the way a network does.
 */
@TestConfiguration(proxyBeanMethods = false)
public class FakeCampaignConfiguration {

    @Bean
    @Primary
    FakeCampaign fakeCampaign(JdbcTemplate jdbc, org.springframework.transaction.PlatformTransactionManager tm) {
        return new FakeCampaign(jdbc, new TransactionTemplate(tm));
    }

    public static class FakeCampaign implements CampaignFacade {

        private final JdbcTemplate jdbc;
        private final TransactionTemplate tx;
        private final AtomicInteger lostBeforeApply = new AtomicInteger();
        private final AtomicInteger lostAfterApply = new AtomicInteger();
        private final List<String> acceptCalls = new CopyOnWriteArrayList<>();
        private volatile Runnable beforeAccept;

        FakeCampaign(JdbcTemplate jdbc, TransactionTemplate tx) {
            this.jdbc = jdbc;
            this.tx = tx;
        }

        /** The next {@code n} accept calls fail before campaign did anything (connection refused). */
        public void failNextAcceptsBeforeApplying(int n) {
            lostBeforeApply.set(n);
        }

        /** The next {@code n} accept calls apply the change and then fail (the answer is lost). */
        public void failNextAcceptsAfterApplying(int n) {
            lostAfterApply.set(n);
        }

        /** One entry per accept call received: {@code campaignId:round}, like the idempotency key. */
        public List<String> acceptCalls() {
            return acceptCalls;
        }

        /** Runs once, just before the next accept call is decided: "the campaign moved on meanwhile". */
        public void beforeAccept(Runnable action) {
            beforeAccept = action;
        }

        public void reset() {
            beforeAccept = null;
            lostBeforeApply.set(0);
            lostAfterApply.set(0);
            acceptCalls.clear();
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

        @Override
        public ProofCampaign acceptProofSubmission(long campaignId, int round, Instant submittedAt,
                                                   Instant reviewDeadline) {
            acceptCalls.add(campaignId + ":" + round);
            if (decrementIfPositive(lostBeforeApply)) {
                throw new CampaignUnavailableException("Connection refused (test)", null);
            }
            Runnable hook = beforeAccept;
            if (hook != null) {
                beforeAccept = null;
                hook.run();
            }
            tx.executeWithoutResult(status -> {
                // The row lock the monolith takes (SELECT ... FOR UPDATE), then the same decision.
                Map<String, Object> row = jdbc.queryForMap(
                        "SELECT status, correction_rounds_used + 1 AS round FROM campaign WHERE id = ? FOR UPDATE",
                        campaignId);
                String current = (String) row.get("status");
                boolean sameRound = ((Number) row.get("round")).intValue() == round;
                boolean accepting = current.equals("ACTIVE") || current.equals("CORRECTIONS_REQUESTED");
                if (accepting && sameRound) {
                    jdbc.update("UPDATE campaign SET status = 'PROOF_SUBMITTED', proof_review_deadline = ?, "
                                    + "updated_at = ? WHERE id = ?", Timestamp.from(reviewDeadline),
                            Timestamp.from(submittedAt), campaignId);
                } else if (!(current.equals("PROOF_SUBMITTED") && sameRound)) {
                    throw new DeliveryProofConflictException("The campaign no longer accepts proof for round "
                            + round + " (it is " + current + ").");
                }
            });
            if (decrementIfPositive(lostAfterApply)) {
                throw new CampaignUnavailableException("Timeout after the change was applied (test)", null);
            }
            return proofCampaign(campaignId);
        }

        private static boolean decrementIfPositive(AtomicInteger counter) {
            int current;
            do {
                current = counter.get();
                if (current <= 0) {
                    return false;
                }
            } while (!counter.compareAndSet(current, current - 1));
            return true;
        }
    }
}
