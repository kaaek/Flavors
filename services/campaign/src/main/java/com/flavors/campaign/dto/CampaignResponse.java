
package com.flavors.campaign.dto;

import com.flavors.dto.BranchResponse;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.campaign.enums.DeliverablePlatform;
import com.flavors.campaign.enums.DeliverableType;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** One of the brand's campaigns in full. Money is integer cents; {@code creator} is null until one is chosen. */
public record CampaignResponse(
        Long id,
        String name,
        CampaignStatus status,
        CreatorView creator,
        List<BranchResponse> branches,
        Long priceOfferedCents,
        LocalDate startDate,
        LocalDate lastPostingDate,
        List<DeliverableView> deliverables,
        String contentRequirements,
        /** A final proof must include at least one screenshot (FR-F5.1). */
        boolean screenshotsRequired,
        Instant sentAt,
        /** Timer A: when the creator's time to answer runs out. */
        Instant responseDeadline,
        Instant brandResponseDeadline,
        Instant reconfirmationDeadline,
        Long agreedPriceCents,
        Instant paymentDeadline,
        Instant acceptedAt,
        Instant createdAt,
        Instant updatedAt,
        /** The escrow status (FR-F7.7); null until the brand starts paying. */
        EscrowStatus escrowStatus,
        boolean reviewEligible) {

    public record CreatorView(Long id, String displayName) {
    }

    public record DeliverableView(DeliverablePlatform platform, DeliverableType type, int count) {
    }
}
