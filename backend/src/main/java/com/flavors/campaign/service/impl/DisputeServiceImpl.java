package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.dto.AdminDisputeDetailResponse;
import com.flavors.campaign.dto.AdminDisputeSummaryResponse;
import com.flavors.campaign.dto.DisputeEvidenceRequest;
import com.flavors.campaign.dto.DisputeResponse;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Dispute;
import com.flavors.campaign.entity.DisputeEvidence;
import com.flavors.campaign.enums.DisputeStatus;
import com.flavors.campaign.mapper.ProofReviewMapper;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.DisputeEvidenceRepository;
import com.flavors.campaign.repository.DisputeRepository;
import com.flavors.campaign.repository.ProofReviewRepository;
import com.flavors.campaign.service.DisputeService;
import com.flavors.entity.Brand;
import com.flavors.entity.CreatorProfile;
import com.flavors.entity.Notification;
import com.flavors.exception.DisputeConflictException;
import com.flavors.exception.DisputeNotFoundException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.payment.api.PaymentFacade;
import com.flavors.proof.api.ProofFacade;
import com.flavors.proof.api.SubmissionRef;
import com.flavors.repository.BrandRepository;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.notification.api.NotificationWritePort;
import com.flavors.service.AuditLogger;
import com.flavors.util.Money;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * UC-F8.1. Every write takes the campaign's row lock first and the dispute's second (the design's order, saga S8), so an
 * evidence post, a decision and a cancellation on one campaign run one after the other and the loser sees the winner.
 */
@Service
public class DisputeServiceImpl implements DisputeService {

    /** Per side. Evidence is for a person to read; this only stops a loop of posts from burying the admin's screen. */
    static final int MAX_EVIDENCE_PER_SIDE = 20;

    private final CampaignRepository campaigns;
    private final DisputeRepository disputes;
    private final DisputeEvidenceRepository evidence;
    private final ProofReviewRepository reviews;
    private final BrandRepository brands;
    private final CreatorProfileRepository creators;
    private final NotificationWritePort notifications;
    private final AuditLogger audit;
    private final CampaignOutbox outbox;
    private final PaymentFacade payments;
    private final ProofFacade proofs;
    private final ProofReviewMapper reviewMapper;
    private final Clock clock;

    @Autowired
    public DisputeServiceImpl(CampaignRepository campaigns, DisputeRepository disputes,
                              DisputeEvidenceRepository evidence, ProofReviewRepository reviews, BrandRepository brands,
                              CreatorProfileRepository creators, NotificationWritePort notifications,
                              AuditLogger audit, CampaignOutbox outbox, PaymentFacade payments, ProofFacade proofs,
                              ProofReviewMapper reviewMapper) {
        this(campaigns, disputes, evidence, reviews, brands, creators, notifications, audit, outbox, payments, proofs,
                reviewMapper, Clock.systemUTC());
    }

    DisputeServiceImpl(CampaignRepository campaigns, DisputeRepository disputes, DisputeEvidenceRepository evidence,
                       ProofReviewRepository reviews, BrandRepository brands, CreatorProfileRepository creators,
                       NotificationWritePort notifications, AuditLogger audit, CampaignOutbox outbox,
                       PaymentFacade payments, ProofFacade proofs, ProofReviewMapper reviewMapper, Clock clock) {
        this.campaigns = campaigns;
        this.disputes = disputes;
        this.evidence = evidence;
        this.reviews = reviews;
        this.brands = brands;
        this.creators = creators;
        this.notifications = notifications;
        this.audit = audit;
        this.outbox = outbox;
        this.payments = payments;
        this.proofs = proofs;
        this.reviewMapper = reviewMapper;
        this.clock = clock;
    }

    // ---- the two sides ------------------------------------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public DisputeResponse view(Side side, long userId, long campaignId) {
        Campaign campaign = partyCampaign(campaigns.findById(campaignId).orElse(null), side, userId);
        Dispute dispute = disputes.findByCampaignId(campaignId).orElseThrow(DisputeNotFoundException::new);
        return response(campaign, dispute, now());
    }

    @Override
    @Transactional
    public DisputeResponse addEvidence(Side side, long userId, long campaignId, DisputeEvidenceRequest request) {
        // Campaign first, dispute second (the design's lock order); another party's campaign looks like none.
        Campaign campaign = partyCampaign(campaigns.findByIdForUpdate(campaignId).orElse(null), side, userId);
        long disputeId = disputes.findIdByCampaignId(campaignId).orElseThrow(DisputeNotFoundException::new);
        Dispute dispute = disputes.findByIdForUpdate(disputeId).orElseThrow(DisputeNotFoundException::new);
        String text = text(request);
        String link = link(request);
        if (text == null && link == null) {
            throw new ValidationFailedException("text", "Add some text, a link, or both.");
        }
        Instant now = now();
        if (!dispute.isOpen()) {
            throw new DisputeConflictException("This dispute was decided, so no more evidence can be added.");
        }
        if (!dispute.acceptsEvidence(now)) {
            throw new DisputeConflictException("The three days for evidence have passed (they ended "
                    + dispute.getEvidenceDeadline() + "). The admin decides with what was added.");
        }
        long mine = evidence.findByDisputeIdOrderByCreatedAtAscIdAsc(dispute.getId()).stream()
                .filter(e -> e.getSubmittedBy().equals(userId)).count();
        if (mine >= MAX_EVIDENCE_PER_SIDE) {
            throw new DisputeConflictException("You added " + MAX_EVIDENCE_PER_SIDE + " pieces of evidence already, "
                    + "which is the most one side can add.");
        }
        DisputeEvidence saved = evidence.saveAndFlush(new DisputeEvidence(dispute.getId(), userId, text, link));
        audit.record("DISPUTE_EVIDENCE_ADDED", "dispute", dispute.getId(), Map.of(
                "campaignId", campaignId, "evidenceId", saved.getId(), "side", side.name(), "submittedBy", userId,
                "hasText", text != null, "hasLink", link != null));
        Long other = side == Side.BRAND ? campaign.getCreatorId() : campaign.getBrandId();
        if (other != null) {
            notifications.save(new Notification(other, campaignId, Notification.DISPUTE_EVIDENCE_ADDED,
                    "The " + (side == Side.BRAND ? "brand" : "creator") + " added evidence to the dispute on campaign "
                            + campaign.getName() + "."));
        }
        return response(campaign, dispute, now);
    }

    // ---- the admin ----------------------------------------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public List<AdminDisputeSummaryResponse> listOpen() {
        Instant now = now();
        return disputes.findByStatusOrderByOpenedAtAscIdAsc(DisputeStatus.OPEN).stream().map(dispute -> {
            Campaign campaign = campaigns.findById(dispute.getCampaignId()).orElseThrow();
            return new AdminDisputeSummaryResponse(dispute.getId(), campaign.getId(), campaign.getName(),
                    brandName(campaign), creatorName(campaign), dispute.getOrigin().name(), dispute.getOpenedAt(),
                    dispute.getEvidenceDeadline(), dispute.decisionDeadline(), now.isAfter(dispute.decisionDeadline()),
                    evidence.countByDisputeId(dispute.getId()), price(campaign));
        }).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public AdminDisputeDetailResponse detail(long disputeId) {
        Dispute dispute = disputes.findById(disputeId).orElseThrow(DisputeNotFoundException::new);
        Campaign campaign = campaigns.findById(dispute.getCampaignId()).orElseThrow(DisputeNotFoundException::new);
        Instant now = now();
        Long latest = proofs.latestSubmitted(campaign.getId()).map(SubmissionRef::id).orElse(null);
        String escrow = payments.escrowStatus(campaign.getId()).map(Enum::name).orElse(null);
        return new AdminDisputeDetailResponse(response(campaign, dispute, now), brandName(campaign),
                creatorName(campaign), escrow, latest, dispute.isOpen() && now.isAfter(dispute.decisionDeadline()),
                reviewMapper.toAgreement(campaign));
    }

    @Override
    @Transactional
    public DisputeResponse decide(long adminId, long disputeId, int creatorSharePercent) {
        if (creatorSharePercent < 0 || creatorSharePercent > 100) {
            throw new ValidationFailedException("creatorSharePercent", "The creator's share is 0 to 100 percent.");
        }
        long campaignId = disputes.findCampaignIdById(disputeId).orElseThrow(DisputeNotFoundException::new);
        // Campaign first, then the dispute (saga S8): two admins deciding at once take turns here, and the second sees the
        // first one's decision (the dispute is loaded only now, under the lock, never before it).
        Campaign campaign = campaigns.findByIdForUpdate(campaignId).orElseThrow(DisputeNotFoundException::new);
        Dispute dispute = disputes.findByIdForUpdate(disputeId).orElseThrow(DisputeNotFoundException::new);
        Instant now = now();
        if (!dispute.isOpen()) {
            // Final (FR-F8.6). Asking for the very same thing again is a retried request, not a change.
            if (Objects.equals(dispute.getCreatorSharePercent(), creatorSharePercent)) {
                return response(campaign, dispute, now);
            }
            throw new DisputeConflictException("This dispute was already decided (the creator gets "
                    + dispute.getCreatorSharePercent() + "%). A decision is final and cannot be changed.");
        }
        if (campaign.getStatus() != CampaignStatus.DISPUTED) {
            throw new DisputeConflictException("The campaign is " + campaign.getStatus() + ", not disputed, so this "
                    + "dispute cannot be decided.");
        }
        dispute.decide(creatorSharePercent, adminId, now);
        campaign.decideDispute(now);
        campaigns.save(campaign);
        outbox.settleDispute(campaign, dispute.getId(), creatorSharePercent, adminId, now);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("campaignId", campaign.getId());
        details.put("creatorSharePercent", creatorSharePercent);
        details.put("decidedBy", adminId);
        details.put("origin", dispute.getOrigin().name());
        details.put("stateVersion", campaign.getStateVersion());
        audit.record("DISPUTE_DECIDED", "dispute", dispute.getId(), details);
        String message = "The admin decided the dispute on campaign " + campaign.getName() + ": the creator gets "
                + creatorSharePercent + "% of the payment (before the 15% fee on that share) and the brand is refunded "
                + "the rest. The decision is final; the money is being moved.";
        notifications.save(new Notification(campaign.getBrandId(), campaign.getId(), Notification.DISPUTE_DECIDED, message));
        if (campaign.getCreatorId() != null) {
            notifications.save(new Notification(campaign.getCreatorId(), campaign.getId(), Notification.DISPUTE_DECIDED,
                    message));
        }
        return response(campaign, dispute, now);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private DisputeResponse response(Campaign campaign, Dispute dispute, Instant now) {
        String reason = dispute.getReviewId() == null ? null
                : reviews.findById(dispute.getReviewId()).map(r -> r.getReason()).orElse(null);
        List<DisputeResponse.Evidence> items = evidence.findByDisputeIdOrderByCreatedAtAscIdAsc(dispute.getId()).stream()
                .map(e -> new DisputeResponse.Evidence(e.getId(), e.getSubmittedBy().equals(campaign.getBrandId())
                        ? "BRAND" : "CREATOR", e.getText(), e.getLink(), e.getCreatedAt()))
                .toList();
        DisputeResponse.Settlement settlement = null;
        if (dispute.getCreatorSharePercent() != null) {
            Money share = Money.ofCents(price(campaign)).percent(dispute.getCreatorSharePercent());
            Money fee = share.percent(15);
            settlement = new DisputeResponse.Settlement(share.cents(), fee.cents(), share.minus(fee).cents(),
                    Money.ofCents(price(campaign)).minus(share).cents());
        }
        return new DisputeResponse(dispute.getId(), campaign.getId(), campaign.getName(), campaign.getStatus().name(),
                dispute.getOrigin().name(), dispute.getStatus().name(), dispute.getOpenedAt(),
                dispute.getEvidenceDeadline(), dispute.decisionDeadline(), dispute.acceptsEvidence(now), reason,
                price(campaign), dispute.getCreatorSharePercent(), dispute.getDecidedAt(), dispute.getSettledAt(),
                settlement, items);
    }

    /** Only the brand that owns the campaign and the creator it was sent to; anyone else gets the same 404. */
    private static Campaign partyCampaign(Campaign campaign, Side side, long userId) {
        boolean party = campaign != null && (side == Side.BRAND ? campaign.getBrandId().equals(userId)
                : campaign.visibleToCreator(userId));
        if (!party) {
            throw new DisputeNotFoundException();
        }
        return campaign;
    }

    private static String text(DisputeEvidenceRequest request) {
        if (request == null || request.text() == null || request.text().isBlank()) {
            return null;
        }
        String text = request.text().trim();
        if (text.length() > DisputeEvidence.MAX_TEXT_LENGTH) {
            throw new ValidationFailedException("text",
                    "The text cannot exceed " + DisputeEvidence.MAX_TEXT_LENGTH + " characters.");
        }
        return text;
    }

    private static String link(DisputeEvidenceRequest request) {
        if (request == null || request.link() == null || request.link().isBlank()) {
            return null;
        }
        String link = request.link().trim();
        if (link.length() > DisputeEvidence.MAX_LINK_LENGTH) {
            throw new ValidationFailedException("link", "The link is too long.");
        }
        try {
            URI uri = URI.create(link);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    || uri.getHost() == null) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw new ValidationFailedException("link", "Enter a link that starts with http:// or https://.");
        }
        return link;
    }

    private String brandName(Campaign campaign) {
        return brands.findById(campaign.getBrandId()).map(Brand::getBusinessName).orElse("Brand " + campaign.getBrandId());
    }

    private String creatorName(Campaign campaign) {
        if (campaign.getCreatorId() == null) {
            return null;
        }
        return Optional.ofNullable(campaign.getCreatorId()).flatMap(creators::findById)
                .map(CreatorProfile::getDisplayName).orElse("Creator " + campaign.getCreatorId());
    }

    private static long price(Campaign campaign) {
        return campaign.getAgreedPriceCents() == null ? 0 : campaign.getAgreedPriceCents();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
