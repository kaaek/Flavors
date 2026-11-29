package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.ActivationResult;
import com.flavors.campaign.api.ActivationResult.Outcome;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignPayability;
import com.flavors.campaign.api.CampaignPaymentState;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.campaign.api.ReleaseAuthorizationState;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Dispute;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.DisputeRepository;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.DeliveryProofNotFoundException;
import com.flavors.service.AuditLogger;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The campaign's published interface for payment and proof. Reads take no lock. The one write, {@link #activate}, runs in
 * its own transaction under the campaign row lock: that is where campaign decides whether a paid charge is wanted.
 */
@Service
public class CampaignFacadeImpl implements CampaignFacade {

    private static final Logger LOGGER = LoggerFactory.getLogger(CampaignFacadeImpl.class);

    private final CampaignRepository campaigns;
    private final CampaignOutbox outbox;
    private final AuditLogger audit;
    private final DisputeRepository disputes;
    private final Clock clock;

    @Autowired
    public CampaignFacadeImpl(CampaignRepository campaigns, CampaignOutbox outbox, AuditLogger audit,
                              DisputeRepository disputes) {
        this(campaigns, outbox, audit, Clock.systemUTC(), disputes);
    }

    CampaignFacadeImpl(CampaignRepository campaigns, CampaignOutbox outbox, AuditLogger audit, Clock clock) {
        this(campaigns, outbox, audit, clock, null);
    }

    CampaignFacadeImpl(CampaignRepository campaigns, CampaignOutbox outbox, AuditLogger audit, Clock clock,
                       DisputeRepository disputes) {
        this.campaigns = campaigns;
        this.outbox = outbox;
        this.audit = audit;
        this.clock = clock;
        this.disputes = disputes;
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignPayability payability(long brandId, long campaignId, Instant now) {
        Campaign campaign = campaigns.findByIdAndBrandId(campaignId, brandId).orElseThrow(CampaignNotFoundException::new);
        boolean payable = campaign.getStatus() == CampaignStatus.AWAITING_PAYMENT && campaign.isPaymentWindowOpen(now);
        return new CampaignPayability(payable, campaign.getStatus(), campaign.getAgreedPriceCents(),
                campaign.getPaymentDeadline(), campaign.getBrandId(), campaign.getCreatorId(), campaign.getName(),
                campaign.getStateVersion());
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignPaymentState paymentState(long campaignId) {
        Campaign campaign = campaigns.findById(campaignId).orElseThrow(CampaignNotFoundException::new);
        return new CampaignPaymentState(campaign.getId(), campaign.getName(), campaign.getBrandId(),
                campaign.getCreatorId(), campaign.getStatus());
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ActivationResult activate(long campaignId, long chargeTransactionId, long amountCents) {
        Campaign campaign = campaigns.findByIdForUpdate(campaignId).orElseThrow(CampaignNotFoundException::new);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (campaign.getActivatedChargeTxnId() != null) {
            // Activated already: by this charge it is a repeat, by another charge this one is money nobody wants.
            return campaign.getActivatedChargeTxnId() == chargeTransactionId
                    ? result(Outcome.ALREADY_ACTIVATED, null, campaign)
                    : refuse(campaign, chargeTransactionId, "OTHER_CHARGE_ACTIVATED");
        }
        if (campaign.getStatus() != CampaignStatus.AWAITING_PAYMENT) {
            return refuse(campaign, chargeTransactionId, "NOT_AWAITING_PAYMENT");
        }
        if (!campaign.isPaymentWindowOpen(now)) {
            return refuse(campaign, chargeTransactionId, "WINDOW_CLOSED");
        }
        if (!Objects.equals(campaign.getAgreedPriceCents(), amountCents)) {
            return refuse(campaign, chargeTransactionId, "AMOUNT_MISMATCH");
        }
        campaign.activate(now, chargeTransactionId);
        audit.record("CAMPAIGN_ACTIVATED", "campaign", campaignId, Map.of("chargeTransactionId", chargeTransactionId));
        outbox.activated(campaign, chargeTransactionId, now);
        outbox.statusChanged(campaign, CampaignStatus.AWAITING_PAYMENT, now);
        return result(Outcome.ACTIVATED, null, campaign);
    }

    private ActivationResult refuse(Campaign campaign, long chargeTransactionId, String reason) {
        LOGGER.warn("Campaign {} refuses charge {}: {} (campaign is {}).", campaign.getId(), chargeTransactionId, reason,
                campaign.getStatus());
        return result(Outcome.REFUSED, reason, campaign);
    }

    private static ActivationResult result(Outcome outcome, String reason, Campaign campaign) {
        return new ActivationResult(outcome, reason, campaign.getStatus(), campaign.getStateVersion());
    }

    @Override
    @Transactional(readOnly = true)
    public ReleaseAuthorizationState releaseAuthorization(long campaignId) {
        Campaign campaign = campaigns.findById(campaignId).orElseThrow(CampaignNotFoundException::new);
        if (campaign.getStatus() == CampaignStatus.DISPUTED && disputes != null) {
            // EEC-54: a decided dispute authorizes the release of the creator's share (saga S8). Not the same thing as
            // an approval's irrevocable authorization (there is no review and no submission), so it is read from the
            // dispute: decided means final.
            var decided = disputes.findByCampaignId(campaignId).filter(d -> !d.isOpen());
            if (decided.isPresent() && decided.get().getCreatorSharePercent() > 0) {
                Dispute dispute = decided.get();
                return new ReleaseAuthorizationState(true, "DISPUTE_DECISION", null, null, campaign.getCreatorId(),
                        campaign.getAgreedPriceCents() == null ? 0 : campaign.getAgreedPriceCents(),
                        campaign.getStateVersion(), dispute.getId(), dispute.getCreatorSharePercent());
            }
            return new ReleaseAuthorizationState(false, null, null, null, campaign.getCreatorId(),
                    campaign.getAgreedPriceCents() == null ? 0 : campaign.getAgreedPriceCents(),
                    campaign.getStateVersion());
        }
        boolean authorized = campaign.isReleaseAuthorized();
        return new ReleaseAuthorizationState(authorized, authorized ? campaign.getReleaseSource().name() : null,
                campaign.getReleaseSubmissionId(), campaign.getReleaseReviewId(), campaign.getCreatorId(),
                campaign.getAgreedPriceCents() == null ? 0 : campaign.getAgreedPriceCents(), campaign.getStateVersion());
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

    private static ProofCampaign proofCampaignOf(Campaign campaign) {
        return new ProofCampaign(campaign.getId(), campaign.getName(), campaign.getStatus(), campaign.getBrandId(),
                campaign.getCreatorId(), campaign.currentProofRound(), campaign.getProofReviewDeadline(),
                campaign.isScreenshotsRequired());
    }
}
