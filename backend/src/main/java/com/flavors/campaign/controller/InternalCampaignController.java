package com.flavors.campaign.controller;

import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Campaign's internal API for the proof service ({@link InternalCampaignsV1}). Not reachable through the gateway and
 * guarded by the shared internal key ({@code InternalApiKeyFilter}); there is no user, so no role checks: the proof
 * service has already authorized its caller.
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

    @PostMapping("/{campaignId}/proof-submitted")
    InternalCampaignsV1.ProofContext proofSubmitted(@PathVariable long campaignId,
                                                    @RequestBody InternalCampaignsV1.ProofSubmitted request) {
        return contextOf(campaigns.acceptProofSubmission(campaignId, request.round(), request.submittedAt(),
                request.reviewDeadline()));
    }

    private static InternalCampaignsV1.ProofContext contextOf(ProofCampaign campaign) {
        return new InternalCampaignsV1.ProofContext(campaign.id(), campaign.name(), campaign.status().name(),
                campaign.brandId(), campaign.creatorId(), campaign.currentProofRound(),
                campaign.proofReviewDeadline(), campaign.screenshotsRequired());
    }
}
