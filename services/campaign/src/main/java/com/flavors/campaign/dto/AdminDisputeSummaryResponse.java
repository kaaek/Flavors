package com.flavors.campaign.dto;

import java.time.Instant;

/** One row of the admin's list of open disputes (FR-F8.4). */
public record AdminDisputeSummaryResponse(long disputeId, long campaignId, String campaignName, String brandName,
                                          String creatorName, String origin, Instant openedAt,
                                          Instant evidenceDeadline, Instant decisionDeadline, boolean overdue,
                                          long evidenceCount, long agreedPriceCents) {
}
