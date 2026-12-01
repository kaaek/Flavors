package com.flavors.campaign.service.impl;


import com.flavors.campaign.dto.CampaignProofReviewsResponse;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.dto.ProofReviewResponse;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.ProofReview;
import com.flavors.proof.api.ProofFacade;
import com.flavors.proof.api.SubmissionRef;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.enums.DisputeOrigin;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.enums.Role;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.campaign.mapper.ProofReviewMapper;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.ProofReviewRepository;
import com.flavors.service.AuditLogger;
import com.flavors.campaign.entity.Campaign.ReleaseSource;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.service.ProofReviewService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.flavors.entity.Notification;
import com.flavors.notification.api.NotificationWritePort;

@Service
public class ProofReviewServiceImpl implements ProofReviewService {

    private final CampaignRepository campaigns;
    private final ProofFacade submissions;
    private final ProofReviewRepository reviews;
    private final ProofReviewMapper mapper;
    private final AuditLogger audit;
    private final CampaignOutbox outbox;
        private final DisputeOpener disputes;
    private final NotificationWritePort notifications;
    private final Clock clock;

    @Autowired
    public ProofReviewServiceImpl(CampaignRepository campaigns, ProofFacade submissions,
                                  ProofReviewRepository reviews, ProofReviewMapper mapper, AuditLogger audit,
                                  CampaignOutbox outbox, DisputeOpener disputes, NotificationWritePort notifications) {
        this(campaigns, submissions, reviews, mapper, audit, outbox, disputes, notifications, Clock.systemUTC());
    }

    ProofReviewServiceImpl(CampaignRepository campaigns, ProofFacade submissions,
                           ProofReviewRepository reviews, ProofReviewMapper mapper, AuditLogger audit,
                           CampaignOutbox outbox, DisputeOpener disputes, NotificationWritePort notifications,
                           Clock clock) {
        this.campaigns = campaigns;
        this.submissions = submissions;
        this.reviews = reviews;
        this.mapper = mapper;
        this.audit = audit;
        this.outbox = outbox;
        this.disputes = disputes;
        this.notifications = notifications;
        this.clock = clock;
    }

    @Override
    @Transactional
    public ProofReviewResponse review(long brandId, long campaignId, long submissionId, ProofReviewRequest request) {
        // Filter ownership in SQL so another brand cannot lock this row. This is the same row lock as EEC-46.
        Campaign campaign = campaigns.findByIdAndBrandIdForUpdate(campaignId, brandId)
                .orElseThrow(DeliveryProofNotFoundException::new);
        SubmissionRef submission = submissions.findSubmitted(campaignId, submissionId)
                .orElseThrow(DeliveryProofNotFoundException::new);
        ProofReviewDecision decision = validateDecision(request);
        String reason = normalizeReason(request.reason(), decision);

        // The submission id is the natural retry key. A lost HTTP response must not consume a second round.
        var existing = reviews.findBySubmissionId(submissionId);
        if (existing.isPresent()) {
            ProofReview saved = existing.get();
            if (saved.getDecision() != decision || !Objects.equals(saved.getReason(), reason)) {
                throw new DeliveryProofConflictException("This proof version already has a different decision.");
            }
            // A replay of an approval repairs a legacy one that never authorized its release (an approval made before
            // release authorization lived on the campaign). Anything already authorized, and every rejection (its
            // freeze command was written in the same transaction as the review), changes nothing.
            if (saved.getDecision() == ProofReviewDecision.APPROVED && !campaign.isReleaseAuthorized()
                    && campaign.getStatus() == CampaignStatus.PROOF_SUBMITTED) {
                authorizeApprovedRelease(campaign, submissionId, saved.getId(), saved.getDecidedAt());
            }
            return mapper.toResponse(saved);
        }
        if (campaign.isReleaseAuthorized()) {
            // The release is irrevocable (design section 1.1): nothing can be decided about this proof any more.
            throw new DeliveryProofConflictException("The release of this campaign's payment is already authorized.");
        }

        SubmissionRef latest = latestSubmission(campaignId);
        // PostgreSQL stores microseconds; the first response and a database-backed retry must be identical.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (campaign.getStatus() != CampaignStatus.PROOF_SUBMITTED || latest == null
                || latest.id() != submissionId || submission.round() != campaign.currentProofRound()) {
            throw new DeliveryProofConflictException("Only the latest proof awaiting review can be reviewed.");
        }
        if (!beforeDeadline(campaign, now)) {
            throw new DeliveryProofConflictException(
                    "The five-day review period has ended.");
        }
        if (decision == ProofReviewDecision.CORRECTIONS_REQUESTED) {
            if (campaign.getCorrectionRoundsUsed() >= 2) {
                throw new DeliveryProofConflictException("Two correction rounds have been used. Approve or reject.");
            }
            campaign.requestProofCorrections(now);
        } else {
            // Clear Timer C. Approval authorizes release; a rejection opens a dispute and freezes the funds.
            campaign.recordProofReview(now);
        }
        ProofReview saved = reviews.saveAndFlush(new ProofReview(submissionId, decision, reason, brandId, now));
        audit.record("PROOF_" + decision.name(), "proof_review", saved.getId(), Map.of(
                "campaignId", campaignId, "submissionId", submissionId, "round", submission.round()));
                               notifyCreator(campaign, decision);
        if (decision == ProofReviewDecision.APPROVED) {
            authorizeApprovedRelease(campaign, submissionId, saved.getId(), now);
        } else if (decision == ProofReviewDecision.REJECTED) {
            // UC-F8.1, FR-F8.1: a rejection opens a dispute. Campaign decided, payment executes: the dispute, the DISPUTED
            // status and the FreezeEscrow command are written in this transaction (saga S5).
            disputes.open(campaign, DisputeOrigin.REJECTION, brandId, saved.getId(), now);
        }
        return mapper.toResponse(saved);
    }

    /** FR-F18.1: the creator learns what the brand decided about the proof. Saved with the review, in one transaction. */
    private void notifyCreator(Campaign campaign, ProofReviewDecision decision) {
        if (campaign.getCreatorId() == null) {
            return;
        }
        String name = campaign.getName();
        Notification notification = switch (decision) {
            case APPROVED -> new Notification(campaign.getCreatorId(), campaign.getId(), Notification.PROOF_APPROVED,
                    "The brand approved your proof for campaign " + name + ".");
            case REJECTED -> new Notification(campaign.getCreatorId(), campaign.getId(), Notification.PROOF_REJECTED,
                    "The brand rejected your proof for campaign " + name + ". A dispute was opened.");
            case CORRECTIONS_REQUESTED -> new Notification(campaign.getCreatorId(), campaign.getId(),
                    Notification.PROOF_CORRECTIONS_REQUESTED,
                    "The brand requested corrections to your proof for campaign " + name + ".");
        };
        notifications.save(notification);
    }
    /**
     * Saga S3. Under the campaign lock, in the review's own transaction: nothing may have been rejected, then the release
     * is authorized (irrevocably) and payment is commanded to execute it.
     */
    private void authorizeApprovedRelease(Campaign campaign, long submissionId, long reviewId, Instant now) {
        if (reviews.findByCampaignId(campaign.getId()).stream()
                .anyMatch(r -> r.getDecision() == ProofReviewDecision.REJECTED)) {
            throw new DeliveryProofConflictException("A rejected campaign cannot authorize release.");
        }
        if (campaign.getCurrentSubmissionId() != null && campaign.getCurrentSubmissionId() != submissionId) {
            throw new DeliveryProofConflictException("Only the latest current proof can authorize release.");
        }
        outbox.authorizeRelease(campaign, ReleaseSource.APPROVAL, submissionId, reviewId, now);
        audit.record("ESCROW_RELEASE_AUTHORIZATION_REQUESTED", "campaign", campaign.getId(), Map.of(
                "submissionId", submissionId, "reviewId", reviewId, "source", ReleaseSource.APPROVAL.name()));
    }

    /**
     * Timer C for one campaign (saga S3, trigger B): the brand did not answer within five days, so the release is
     * authorized without a review row. Runs in its own transaction; the candidate query is only a snapshot, so every rule
     * is re-checked here under the campaign lock.
     *
     * @return false when the campaign is no longer eligible (nothing changed)
     */
    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public boolean authorizeOverdue(long campaignId) {
        Campaign campaign = campaigns.findByIdForUpdate(campaignId).orElse(null);
        // Read time after obtaining the lock: the candidate query is only a snapshot.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (campaign == null || campaign.getStatus() != CampaignStatus.PROOF_SUBMITTED
                || campaign.isReleaseAuthorized()
                || campaign.getProofReviewDeadline() == null || now.isBefore(campaign.getProofReviewDeadline())
                || campaign.getCurrentSubmissionId() == null || campaign.getCurrentSubmissionRound() == null
                || campaign.getCurrentSubmissionRound() != campaign.currentProofRound()
                || reviews.findBySubmissionId(campaign.getCurrentSubmissionId()).isPresent()
                || reviews.findByCampaignId(campaignId).stream()
                    .anyMatch(r -> r.getDecision() == ProofReviewDecision.REJECTED)) {
            return false;
        }
        // Ends only this review timer; no synthetic brand review.
        campaign.recordProofReview(now);
        outbox.authorizeRelease(campaign, ReleaseSource.TIMER_C, campaign.getCurrentSubmissionId(), null, now);
        audit.record("ESCROW_RELEASE_AUTHORIZATION_REQUESTED", "campaign", campaignId, Map.of(
                "submissionId", campaign.getCurrentSubmissionId(), "source", ReleaseSource.TIMER_C.name()));
                        notifyAutomaticRelease(campaign);
        return true;
    }
    /** FR-F18.4: on day 5 both sides learn that the payment is being released automatically. */
    private void notifyAutomaticRelease(Campaign campaign) {
        String name = campaign.getName();
        notifications.save(new Notification(campaign.getBrandId(), campaign.getId(), Notification.PAYMENT_AUTO_RELEASE,
                "The review period for campaign " + name
                        + " ended without a decision, so the payment is being released to the creator automatically."));
        if (campaign.getCreatorId() != null) {
            notifications.save(new Notification(campaign.getCreatorId(), campaign.getId(),
                    Notification.PAYMENT_AUTO_RELEASE,
                    "The brand did not review your proof for campaign " + name
                            + " in time, so your payment is being released automatically."));
        }
    }
    @Override
    @Transactional(readOnly = true)
    public CampaignProofReviewsResponse history(long userId, Role role, long campaignId) {
        Campaign campaign = campaigns.findById(campaignId).orElseThrow(DeliveryProofNotFoundException::new);
        boolean owns = role == Role.ADMIN
                || (role == Role.BRAND && campaign.getBrandId().equals(userId))
                || (role == Role.CREATOR && campaign.visibleToCreator(userId));
        if (!owns) {
            throw new DeliveryProofNotFoundException();
        }
        SubmissionRef latest = latestSubmission(campaignId);
        List<ProofReview> history = reviews.findByCampaignId(campaignId);
        boolean latestReviewed = latest != null && history.stream()
                .anyMatch(review -> review.getSubmissionId().equals(latest.id()));
        boolean canReview = role == Role.BRAND && campaign.getStatus() == CampaignStatus.PROOF_SUBMITTED
                && latest != null && latest.round() == campaign.currentProofRound()
                && !latestReviewed && beforeDeadline(campaign, clock.instant());
        List<ProofReviewDecision> available = List.of();
        if (canReview) {
            available = campaign.getCorrectionRoundsUsed() >= 2
                    ? List.of(ProofReviewDecision.APPROVED, ProofReviewDecision.REJECTED)
                    : List.of(ProofReviewDecision.APPROVED, ProofReviewDecision.CORRECTIONS_REQUESTED,
                            ProofReviewDecision.REJECTED);
        }
        return new CampaignProofReviewsResponse(campaignId, campaign.getStatus(), campaign.getCorrectionRoundsUsed(),
                campaign.getProofReviewDeadline(), latest == null ? null : latest.id(),
                mapper.toAgreement(campaign), available, history.stream().map(mapper::toResponse).toList());
    }

    @Override
    @Transactional(readOnly = true)
    public List<Long> findOverdueCampaignIds() {
        // UC-F7.2 must re-lock and recheck each candidate before releasing funds; this is only a snapshot.
        return campaigns.findOverdueProofCampaignIds(clock.instant(), PageRequest.of(0, 100));
    }

    private SubmissionRef latestSubmission(long campaignId) {
        return submissions.latestSubmitted(campaignId).orElse(null);
    }

    private static boolean beforeDeadline(Campaign campaign, Instant now) {
        return campaign.getProofReviewDeadline() != null && now.isBefore(campaign.getProofReviewDeadline());
    }

    private static ProofReviewDecision validateDecision(ProofReviewRequest request) {
        if (request == null || request.decision() == null) {
            throw new ValidationFailedException("decision", "Choose approve, request corrections or reject.");
        }
        return request.decision();
    }

    private static String normalizeReason(String value, ProofReviewDecision decision) {
        if (value != null && value.length() > 2000) {
            throw new ValidationFailedException("reason", "The reason cannot exceed 2000 characters.");
        }
        String reason = value == null || value.isBlank() ? null : value.trim();
        if (decision == ProofReviewDecision.REJECTED && reason == null) {
            throw new ValidationFailedException("reason", "A reason is required to reject delivered work.");
        }
        return reason;
    }
}
