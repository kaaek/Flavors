package com.flavors.campaign.dto;

/**
 * What the admin reviews (FR-F8.4): the dispute with both sides' evidence, the agreed terms the work is checked against,
 * and where the proof is. The proof itself (links and screenshots) is read from the proof service's own admin endpoint,
 * {@code GET /api/admin/campaigns/{campaignId}/proof}, which the screen calls with {@code campaignId}.
 *
 * @param escrowStatus the payment's status as payment reports it ({@code FROZEN} while the dispute is open); may be null
 * @param latestSubmissionId the newest proof version, or null when no proof was ever submitted
 */
public record AdminDisputeDetailResponse(DisputeResponse dispute, String brandName, String creatorName,
                                         String escrowStatus, Long latestSubmissionId, boolean overdue,
                                         ProofReviewAgreementResponse agreement) {
}
