package com.flavors.contracts.events.v1;

/**
 * Campaign to proof (saga S2): the campaign no longer accepts this proof (cancelled, expired, another round, ...).
 * Proof compensates by putting the submission back to a draft.
 *
 * @param reason a human-readable sentence (for the creator and the audit trail), not a code
 */
public record CampaignProofSubmissionRefusedV1(long campaignId, long submissionId, int round, String reason) {

    public static final String TYPE = "campaign.proof-submission-refused";
    public static final int VERSION = 1;
}
