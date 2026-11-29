package com.flavors.campaign.dto;

import java.time.Instant;
import java.util.List;

/**
 * A dispute as the two sides and the admin read it (UC-F8.1).
 *
 * @param origin              {@code REJECTION} or {@code CANCELLATION}
 * @param status              {@code OPEN} or {@code DECIDED}
 * @param reason              the brand's reason for rejecting the work; null when a cancellation opened the dispute
 * @param canAddEvidence      the caller's side may still add evidence (open, and before {@code evidenceDeadline})
 * @param decisionDeadline    when the admin is expected to decide; nothing happens automatically when it passes
 * @param creatorSharePercent the decision; null while open
 * @param settlement          what the decision moves, once decided; null while open
 * @param settledAt           when payment confirmed the money; null until then
 */
public record DisputeResponse(long disputeId, long campaignId, String campaignName, String campaignStatus,
                              String origin, String status, Instant openedAt, Instant evidenceDeadline,
                              Instant decisionDeadline, boolean canAddEvidence, String reason, long agreedPriceCents,
                              Integer creatorSharePercent, Instant decidedAt, Instant settledAt,
                              Settlement settlement, List<Evidence> evidence) {

    /** The cents of a decision: {@code share = price x percent}, {@code fee = 15% of share}, {@code net = share - fee}. */
    public record Settlement(long shareCents, long feeCents, long creatorNetCents, long refundedCents) {
    }

    /** @param side {@code BRAND} or {@code CREATOR}: who added it */
    public record Evidence(long id, String side, String text, String link, Instant createdAt) {
    }
}
