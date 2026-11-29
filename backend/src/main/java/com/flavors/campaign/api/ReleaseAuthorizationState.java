package com.flavors.campaign.api;

/**
 * What payment checks right before it dispatches a payout (money-flow design S4): did campaign authorize this release,
 * and is it still the same one. Payment fails closed: anything but {@code authorized} with the same identity, a timeout
 * included, means no dispatch.
 *
 * @param source       {@code APPROVAL} or {@code TIMER_C}; null when not authorized
 * @param reviewId     the approving review; null for Timer C
 * @param creatorId    who the money is paid to
 */
public record ReleaseAuthorizationState(boolean authorized, String source, Long submissionId, Long reviewId,
                                        Long creatorId, long agreedPriceCents, long campaignVersion) {
}
