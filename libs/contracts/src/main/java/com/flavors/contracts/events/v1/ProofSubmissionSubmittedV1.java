package com.flavors.contracts.events.v1;

import java.time.Instant;

/**
 * Proof to campaign (saga S2): the creator's final submission is stored (SUBMITTED). Campaign accepts it
 * ({@link CampaignProofSubmissionAcceptedV1}) or refuses it ({@link CampaignProofSubmissionRefusedV1}).
 *
 * @param round the proof round, 1 for the first version, one more per accepted correction request
 */
public record ProofSubmissionSubmittedV1(long campaignId, long submissionId, int round, long creatorId,
                                         Instant submittedAt) {

    public static final String TYPE = "proof.submission-submitted";
    public static final int VERSION = 1;
}
