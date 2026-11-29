package com.flavors.proof.service.impl;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * A backstop for saga S2 (EEC-95 P2b): finds a proof that is SUBMITTED here although the campaign has not accepted it for
 * longer than the grace period. With the outbox event this is no longer a normal state: the event waits in the outbox and
 * in the queue until campaign answers, and a refusal is compensated by the {@code campaign.proof-submission-refused}
 * consumer. It still happens while campaign or the broker is down for longer than the grace, and this makes it visible.
 * Campaign is "still waiting" when it is ACTIVE or CORRECTIONS_REQUESTED at the very round of that submission (an accepted
 * proof moves it to PROOF_SUBMITTED, and a correction request moves it to the next round).
 *
 * <p>It only detects and logs ({@code PROOF_SUBMISSION_UNACCEPTED}); the repair is the event itself, which is delivered as
 * soon as the outage ends. Reads campaign's table: a temporary cross-read until the data is split (P3).
 */
@Component
public class UnacceptedSubmissionAuditor {

    private static final Logger LOGGER = LoggerFactory.getLogger(UnacceptedSubmissionAuditor.class);

    /** A SUBMITTED proof the campaign has not accepted. */
    public record Unaccepted(long submissionId, long campaignId, int round, Instant submittedAt,
                             String campaignStatus) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Duration grace;

    public UnacceptedSubmissionAuditor(JdbcTemplate jdbc, Clock clock,
                                       @Value("${flavors.proof.reconcile.grace:PT2M}") Duration grace) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.grace = grace;
    }

    /** Submissions sent before {@code cutoff} that campaign still waits for. */
    public List<Unaccepted> findUnaccepted(Instant cutoff) {
        return jdbc.query("""
                SELECT s.id, s.campaign_id, s.round, s.submitted_at, c.status
                FROM proof_submission s
                JOIN campaign c ON c.id = s.campaign_id
                WHERE s.status = 'SUBMITTED'
                  AND s.submitted_at < ?
                  AND c.status IN ('ACTIVE', 'CORRECTIONS_REQUESTED')
                  AND s.round = c.correction_rounds_used + 1
                ORDER BY s.submitted_at
                """,
                (rs, row) -> new Unaccepted(rs.getLong("id"), rs.getLong("campaign_id"), rs.getInt("round"),
                        rs.getTimestamp("submitted_at").toInstant(), rs.getString("status")),
                java.sql.Timestamp.from(cutoff));
    }

    @Scheduled(fixedDelayString = "${flavors.proof.reconcile.interval:PT5M}",
            initialDelayString = "${flavors.proof.reconcile.interval:PT5M}")
    public void logUnaccepted() {
        List<Unaccepted> found;
        try {
            found = findUnaccepted(clock.instant().minus(grace));
        } catch (RuntimeException e) {
            LOGGER.warn("Could not check for unaccepted proof submissions: {}", e.toString());
            return;
        }
        for (Unaccepted u : found) {
            LOGGER.warn("PROOF_SUBMISSION_UNACCEPTED: submission {} (round {}) of campaign {} was sent at {} but the "
                    + "campaign is still {}. Its event is delivered when campaign and the broker are back; check the "
                    + "outbox and the campaign.events-in queue if this repeats.",
                    u.submissionId(), u.round(), u.campaignId(), u.submittedAt(), u.campaignStatus());
        }
    }
}
