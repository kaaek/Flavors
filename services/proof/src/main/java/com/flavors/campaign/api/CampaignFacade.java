package com.flavors.campaign.api;

import java.time.Instant;

/**
 * What the proof service asks of the campaign service. In the monolith this was an in-process facade that took the
 * campaign's row lock for the caller's transaction; since EEC-95 P2a it is implemented by an HTTP client
 * ({@code RestCampaignFacade}) over campaign's internal API ({@code InternalCampaignsV1}), so no lock and no
 * transaction span the two services. Same method names and records as the monolith's {@code CampaignFacade}.
 */
public interface CampaignFacade {

    /**
     * The creator's campaign. No row lock is held any more (the {@code lock} flag of the monolith's facade is gone):
     * the status is read, not reserved.
     *
     * @throws com.flavors.exception.DeliveryProofNotFoundException if it is not hers or not visible yet
     */
    ProofCampaign proofCampaignForCreator(long creatorId, long campaignId);

    /** @throws com.flavors.exception.DeliveryProofNotFoundException if the campaign is not this brand's */
    ProofCampaign proofCampaignForBrand(long brandId, long campaignId);

    /** @throws com.flavors.exception.DeliveryProofNotFoundException if there is no such campaign */
    ProofCampaign proofCampaign(long campaignId);

    /**
     * Asks campaign to accept the final proof of {@code round}: it locks itself, re-checks that it still accepts proof,
     * moves to PROOF_SUBMITTED and starts Timer C. Idempotent for a round it already accepted.
     *
     * @return the campaign as it is now
     * @throws com.flavors.exception.DeliveryProofConflictException if campaign refused (it moved on): nothing changed
     * @throws CampaignUnavailableException if campaign did not answer: the outcome is unknown, repeat the call
     */
    ProofCampaign acceptProofSubmission(long campaignId, int round, Instant submittedAt, Instant reviewDeadline);
}
