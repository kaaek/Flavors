package com.flavors.campaign.api;

import java.time.Instant;

/**
 * (Copy for the proof service, built from the campaign's {@code InternalCampaignsV1.ProofContext}.)
 * The campaign facts the proof side works with: who owns it, where it is, which proof round is open. A snapshot taken
 * when the facade was asked; ask again after a change (for example after {@link CampaignFacade#acceptProofSubmission}).
 */
public record ProofCampaign(long id, String name, CampaignStatus status, Long brandId, Long creatorId,
                            int currentProofRound, Instant proofReviewDeadline, boolean screenshotsRequired) {

    /**
     * The creator's campaign pages' rule (Architecture section 16): a draft that already names her is not hers to see
     * until it is sent, so it answers 404 like someone else's campaign or an unknown id.
     */
    public boolean visibleToCreator(long creatorId) {
        return status != CampaignStatus.DRAFT && this.creatorId != null && this.creatorId.equals(creatorId);
    }
}
