package com.flavors.contracts.events.v1;

import java.time.Instant;

/** Campaign to proof (saga S2): the submission was accepted; the campaign is PROOF_SUBMITTED and Timer C counts. */
public record CampaignProofSubmissionAcceptedV1(long campaignId, long submissionId, int round,
                                                Instant reviewDeadline) {

    public static final String TYPE = "campaign.proof-submission-accepted";
    public static final int VERSION = 1;
}
