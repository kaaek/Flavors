package com.flavors.proof;

import com.flavors.campaign.api.CampaignFacade;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * What the creator's final submit does since the proof service is a separate deployable (EEC-95 P2a), for tests of
 * campaign review and payment that need a SUBMITTED proof: the proof service's write (a SUBMITTED row and its link),
 * then the call it makes to campaign ({@code acceptProofSubmission}, here in process). The real submit flow is tested in
 * {@code services/proof}.
 */
public class TestProofSubmitter {

    private final JdbcTemplate jdbc;
    private final CampaignFacade campaigns;

    public TestProofSubmitter(JdbcTemplate jdbc, CampaignFacade campaigns) {
        this.jdbc = jdbc;
        this.campaigns = campaigns;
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
        campaigns.acceptProofSubmission(campaignId, round, submittedAt, submittedAt.plus(Duration.ofDays(5)));
        return id;
    }
}
