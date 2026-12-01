package com.flavors.campaign.api;

/**
 * (Copy for the proof service: the values the campaign service reports in {@code ProofContext.status}.)
 * Where a campaign is in its life (the values of the status check in V3). Only COMPLETED
 * campaigns can be featured on a portfolio (EX-F1.2.1).
 */
public enum CampaignStatus {
    DRAFT,
    AWAITING_CREATOR_RESPONSE,
    COUNTERED,
    AWAITING_CREATOR_RECONFIRMATION,
    REJECTED,
    DECLINED,
    EXPIRED,
    AWAITING_PAYMENT,
    ACTIVE,
    PROOF_SUBMITTED,
    CORRECTIONS_REQUESTED,
    DISPUTED,
    COMPLETED,
    CANCELLED,
    REMOVED
}