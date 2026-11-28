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
 * Makes the known gap of the interim partial saga (EEC-95 P2a) visible: a proof that is SUBMITTED here although the
 * campaign has not accepted it. That happens when the creator's final submit committed but the call to campaign failed
 * and the creator never sent it again. Campaign is "still waiting" when it is ACTIVE or CORRECTIONS_REQUESTED at the
 * very round of that submission (an accepted proof moves it to PROOF_SUBMITTED, and a correction request moves it to
 * the next round).
 *
 * <p>It only detects and logs ({@code PROOF_SUBMISSION_UNACCEPTED}); there is no automatic repair, because that is what
 * the outbox event of P2b is for. Not detected: a refusal whose compensation failed after the campaign moved on (the
 * error log {@code PROOF_SUBMISSION_NOT_REVERTED} is then the only trace). Reads campaign's table: a temporary
 * cross-read until the data is split.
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
                    + "campaign is still {}. The creator must send the proof again to complete it.",
                    u.submissionId(), u.round(), u.campaignId(), u.submittedAt(), u.campaignStatus());
        }
    }
}
