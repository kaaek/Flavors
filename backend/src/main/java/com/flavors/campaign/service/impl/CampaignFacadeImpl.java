package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignPaymentState;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.PayableCampaign;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.CampaignResponseStateException;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The campaign's published interface for payment and proof. Joins the caller's transaction; owns none of its own,
 * except {@link #acceptProofSubmission}, which is an entry point for the proof service's HTTP call.
 */
@Service
public class CampaignFacadeImpl implements CampaignFacade {

    private final CampaignRepository campaigns;

    public CampaignFacadeImpl(CampaignRepository campaigns) {
        this.campaigns = campaigns;
    }

    @Override
    public PayableCampaign lockPayableCampaign(long brandId, long campaignId, Instant now) {
        Campaign campaign = campaigns.findByIdForUpdate(campaignId)
                .filter(c -> Objects.equals(c.getBrandId(), brandId))
                .orElseThrow(CampaignNotFoundException::new);
        if (campaign.getStatus() != CampaignStatus.AWAITING_PAYMENT) {
            throw new CampaignResponseStateException(
                    "This can't be paid: the campaign is " + campaign.getStatus() + ", not AWAITING_PAYMENT.");
        }
        if (!campaign.isPaymentWindowOpen(now)) {
            throw new CampaignResponseStateException("The time to pay for this campaign has passed.");
        }
        return new PayableCampaign(campaign.getId(), campaign.getAgreedPriceCents());
    }

    @Override
    public void assertPayableNow(long campaignId, Instant now) {
        Campaign campaign = campaigns.findByIdForUpdate(campaignId).orElseThrow(CampaignNotFoundException::new);
        if (campaign.getStatus() != CampaignStatus.AWAITING_PAYMENT || !campaign.isPaymentWindowOpen(now)) {
            throw new CampaignResponseStateException("This can't be paid now: the payment window has closed.");
        }
    }

    @Override
    public CampaignPaymentState lockForPaymentUpdate(long campaignId) {
        Campaign campaign = campaigns.findByIdForUpdate(campaignId).orElseThrow(CampaignNotFoundException::new);
        return new CampaignPaymentState(campaign.getId(), campaign.getName(), campaign.getBrandId(),
                campaign.getCreatorId(), campaign.getStatus());
    }

    @Override
    public boolean isPaymentWindowOpen(long campaignId, Instant now) {
        return campaigns.findById(campaignId).orElseThrow(CampaignNotFoundException::new).isPaymentWindowOpen(now);
    }

    @Override
    public void activate(long campaignId, Instant now) {
        campaigns.findById(campaignId).orElseThrow(CampaignNotFoundException::new).activate(now);
    }

    @Override
    public void requireOwnedByBrand(long brandId, long campaignId) {
        campaigns.findByIdAndBrandId(campaignId, brandId).orElseThrow(CampaignNotFoundException::new);
    }

    @Override
    public void requireReceivedByCreator(long creatorId, long campaignId) {
        campaigns.findById(campaignId)
                .filter(c -> Objects.equals(c.getCreatorId(), creatorId))
                .filter(c -> c.getStatus() != CampaignStatus.DRAFT)
                .orElseThrow(CampaignNotFoundException::new);
    }

    @Override
    public ProofCampaign proofCampaign(long campaignId) {
        return campaigns.findById(campaignId)
                .map(CampaignFacadeImpl::proofCampaignOf)
                .orElseThrow(DeliveryProofNotFoundException::new);
    }

    @Override
    @Transactional
    public ProofCampaign acceptProofSubmission(long campaignId, int round, Instant submittedAt,
                                               Instant reviewDeadline) {
        Campaign campaign = campaigns.findByIdForUpdate(campaignId).orElseThrow(DeliveryProofNotFoundException::new);
        boolean accepting = campaign.getStatus() == CampaignStatus.ACTIVE
                || campaign.getStatus() == CampaignStatus.CORRECTIONS_REQUESTED;
        if (accepting && campaign.currentProofRound() == round) {
            campaign.markProofSubmitted(submittedAt, reviewDeadline);
        } else if (campaign.getStatus() == CampaignStatus.PROOF_SUBMITTED && campaign.currentProofRound() == round) {
            // A repeat of a call that already succeeded (its answer was lost): nothing to do.
            return proofCampaignOf(campaign);
        } else {
            throw new DeliveryProofConflictException("The campaign no longer accepts proof for round " + round
                    + " (it is " + campaign.getStatus() + ").");
        }
        return proofCampaignOf(campaign);
    }

    private static ProofCampaign proofCampaignOf(Campaign campaign) {
        return new ProofCampaign(campaign.getId(), campaign.getName(), campaign.getStatus(), campaign.getBrandId(),
                campaign.getCreatorId(), campaign.currentProofRound(), campaign.getProofReviewDeadline(),
                campaign.isScreenshotsRequired());
    }
}
