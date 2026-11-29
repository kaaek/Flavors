package com.flavors.proof;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * What the creator's final submit and campaign's acceptance of it amount to once both happened (saga S2), for tests of
 * campaign review and payment that need a SUBMITTED proof the campaign accepted: the proof service's write (a SUBMITTED
 * row and its link) and campaign's decision (PROOF_SUBMITTED, Timer C, the accepted submission). The real submit flow is
 * tested in {@code services/proof} and campaign's handler in {@code CampaignEventHandlersIT}.
 */
public class TestProofSubmitter {

    private final JdbcTemplate jdbc;

    public TestProofSubmitter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Sends the open round's final proof with one link; returns the submission id. */
    public long submit(long campaignId, String url) {
        int round = jdbc.queryForObject("SELECT correction_rounds_used + 1 FROM campaign WHERE id = ?", Integer.class,
                campaignId);
        Instant submittedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        long id = jdbc.queryForObject("""
                INSERT INTO proof_submission (campaign_id, round, status, submitted_at)
                VALUES (?, ?, 'SUBMITTED', ?) RETURNING id
                """, Long.class, campaignId, round, Timestamp.from(submittedAt));
        jdbc.update("INSERT INTO proof_link (submission_id, url) VALUES (?, ?)", id, url);
        jdbc.update("""
                UPDATE campaign SET status = 'PROOF_SUBMITTED', proof_review_deadline = ?, updated_at = ?,
                    current_submission_id = ?, current_submission_round = ?, state_version = state_version + 1
                WHERE id = ?
                """, Timestamp.from(submittedAt.plus(Duration.ofDays(5))), Timestamp.from(submittedAt), id, round,
                campaignId);
        return id;
    }
}
