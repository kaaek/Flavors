package com.flavors.campaign.controller;

import com.flavors.campaign.api.ActivationResult;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignPayability;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.campaign.api.ReleaseAuthorizationState;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import java.time.Instant;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Campaign's internal API ({@link InternalCampaignsV1}). Not reachable through the gateway and guarded by the shared
 * internal key ({@code InternalApiKeyFilter}); there is no user, so no role checks: the calling service has already
 * authorized its caller. The proof service reads the proof context here. The final submit is not a call any more: it is
 * the {@code proof.submission-submitted} event (saga S2).
 */
@RestController
@RequestMapping("/internal/campaigns")
public class InternalCampaignController {

    private final CampaignFacade campaigns;

    public InternalCampaignController(CampaignFacade campaigns) {
        this.campaigns = campaigns;
    }

    @GetMapping("/{campaignId}/proof-context")
    InternalCampaignsV1.ProofContext proofContext(@PathVariable long campaignId) {
        return contextOf(campaigns.proofCampaign(campaignId));
    }

    /** "May this brand pay now?" (payment, saga S1 step 1). A plain read, no lock; 404 when it is not this brand's. */
    @GetMapping("/{campaignId}/payability")
    InternalCampaignsV1.Payability payability(@PathVariable long campaignId, @RequestParam long brandId) {
        CampaignPayability payability = campaigns.payability(brandId, campaignId, Instant.now());
        return new InternalCampaignsV1.Payability(payability.payable(), payability.status().name(),
                payability.agreedPriceCents(), payability.paymentDeadline(), payability.brandId(),
                payability.creatorId(), payability.name(), payability.campaignVersion());
    }

    /** "This charge was paid" (payment, saga S1 step 3): campaign decides under its row lock. Idempotent per charge. */
    @PostMapping("/{campaignId}/activation")
    InternalCampaignsV1.ActivationResult activation(@PathVariable long campaignId,
                                                    @RequestBody InternalCampaignsV1.Activation request) {
        ActivationResult result = campaigns.activate(campaignId, request.chargeTransactionId(), request.amountCents());
        return new InternalCampaignsV1.ActivationResult(result.outcome().name(), result.reason(),
                result.status().name(), result.campaignVersion());
    }

    /** Payment's last check before a payout is dispatched (saga S4); it fails closed on anything but authorized. */
    @GetMapping("/{campaignId}/release-authorization")
    InternalCampaignsV1.ReleaseAuthorization releaseAuthorization(@PathVariable long campaignId) {
        ReleaseAuthorizationState state = campaigns.releaseAuthorization(campaignId);
        return new InternalCampaignsV1.ReleaseAuthorization(state.authorized(), state.source(), state.submissionId(),
                state.reviewId(), state.creatorId(), state.agreedPriceCents(), state.campaignVersion(), state.disputeId(),
                state.creatorSharePercent());
    }

    private static InternalCampaignsV1.ProofContext contextOf(ProofCampaign campaign) {
        return new InternalCampaignsV1.ProofContext(campaign.id(), campaign.name(), campaign.status().name(),
                campaign.brandId(), campaign.creatorId(), campaign.currentProofRound(),
                campaign.proofReviewDeadline(), campaign.screenshotsRequired());
    }
}
