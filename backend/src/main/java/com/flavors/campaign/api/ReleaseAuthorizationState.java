package com.flavors.campaign.api;

/**
 * What payment checks right before it dispatches a payout (money-flow design S4): did campaign authorize this release,
 * and is it still the same one. Payment fails closed: anything but {@code authorized} with the same identity, a timeout
 * included, means no dispatch.
 *
 * @param source       {@code APPROVAL}, {@code TIMER_C} or {@code DISPUTE_DECISION}; null when not authorized
 * @param reviewId     the approving review; null for Timer C and for a dispute decision
 * @param creatorId    who the money is paid to
 * @param disputeId    the decided dispute, for {@code DISPUTE_DECISION} (EEC-54); null otherwise
 * @param creatorSharePercent the admin's decision, 0 to 100, for {@code DISPUTE_DECISION}; null otherwise
 */
public record ReleaseAuthorizationState(boolean authorized, String source, Long submissionId, Long reviewId,
                                        Long creatorId, long agreedPriceCents, long campaignVersion, Long disputeId,
                                        Integer creatorSharePercent) {

    /** A full release (approval or Timer C): no dispute. */
    public ReleaseAuthorizationState(boolean authorized, String source, Long submissionId, Long reviewId,
                                     Long creatorId, long agreedPriceCents, long campaignVersion) {
        this(authorized, source, submissionId, reviewId, creatorId, agreedPriceCents, campaignVersion, null, null);
    }
}
