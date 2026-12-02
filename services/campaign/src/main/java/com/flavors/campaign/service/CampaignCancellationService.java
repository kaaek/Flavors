package com.flavors.campaign.service;

import com.flavors.campaign.dto.CancelCampaignResponse;
import com.flavors.campaign.dto.CancellationOptionsResponse;
import com.flavors.campaign.dto.PostingExtensionResponse;
import com.flavors.campaign.dto.CreatorWarningResponse;
import com.flavors.campaign.dto.ProfileWarningResponse;
import java.time.LocalDate;
import java.util.List;

/**
 * UC-F9.1 (EEC-55): the brand or the creator cancels a campaign, and the brand's one extension of the last posting date.
 * Campaign decides under its row lock; the money is a command to payment ({@code RefundEscrow}, {@code ClosePaymentWindow}),
 * never a call inside the transaction (docs/EEC-95-money-flow-design.md, saga S6).
 */
public interface CampaignCancellationService {

    /** Who asks. The brand owns the campaign; the creator is the one it was sent to. */
    enum Side { BRAND, CREATOR }

    /**
     * Cancels the campaign by the rules of its stage (FR-F9.1 to F9.5). Idempotent per key.
     *
     * @throws com.flavors.exception.CampaignNotFoundException           not this user's campaign
     * @throws com.flavors.exception.CampaignCancellationException       the stage does not allow it (409)
     * @throws com.flavors.exception.CancellationRequiresDisputeException work started and no dispute process (409)
     */
    CancelCampaignResponse cancel(Side side, long userId, long campaignId, String idempotencyKey);

    /** What a cancel would do now, and how the campaign was cancelled if it was. A plain read. */
    CancellationOptionsResponse options(Side side, long userId, long campaignId);

    /**
     * FR-F9.4: no proof arrived by the last posting date, so the brand moves the date, once.
     *
     * @throws com.flavors.exception.CampaignCancellationException the campaign is not waiting for proof past its date, or
     *                                                             the extension was used (409)
     * @throws com.flavors.exception.ValidationFailedException     the new date is not allowed (400)
     */
    PostingExtensionResponse extendPostingDate(long brandId, long campaignId, LocalDate newLastPostingDate);

    /** The warnings on this user's profile, newest first (FR-F9.2). */
    List<ProfileWarningResponse> warnings(long userId);

    /** The warnings on a creator's profile as a brand sees them, newest first (FR-F9.2). */
    List<CreatorWarningResponse> creatorWarnings(long creatorId);
}
