package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.dto.CancelCampaignResponse;
import com.flavors.campaign.dto.CancellationOptionsResponse;
import com.flavors.campaign.dto.PostingExtensionResponse;
import com.flavors.campaign.dto.CreatorWarningResponse;
import com.flavors.campaign.dto.ProfileWarningResponse;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Cancellation;
import com.flavors.campaign.enums.CancellationOutcome;
import com.flavors.campaign.enums.CancellationStage;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.CancellationRepository;
import com.flavors.campaign.service.CampaignCancellationService;
import com.flavors.campaign.service.CancellationDisputeGateway;
import com.flavors.entity.Notification;
import com.flavors.entity.ProfileWarning;
import com.flavors.exception.CampaignCancellationException;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.CancellationRequiresDisputeException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.notification.api.NotificationWritePort;
import com.flavors.repository.ProfileWarningRepository;
import com.flavors.service.AuditLogger;
import com.flavors.service.IdempotencyService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * UC-F9.1, EEC-55. Every decision is taken under the campaign row lock ({@code findByIdForUpdate}), so a cancel, a late
 * payment (activation), Timer B, an approval and Timer C on one campaign run one after the other and the loser sees the
 * winner's state (money-flow design, sagas S1b, S3, S5 and S6). The money is never touched here: the decision becomes a
 * command in the outbox, in the same transaction, and payment executes it.
 */
@Service
public class CampaignCancellationServiceImpl implements CampaignCancellationService {

    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 200;

    /** The new last posting date may be at most this many days after today (FR-F9.4 does not give a length). */
    static final int MAX_POSTING_EXTENSION_DAYS = 14;

    private final CampaignRepository campaigns;
    private final CancellationRepository cancellations;
    private final ProfileWarningRepository warnings;
    private final NotificationWritePort notifications;
    private final AuditLogger audit;
    private final CampaignOutbox outbox;
    private final IdempotencyService idempotency;
    private final CancellationDisputeGateway disputes;
    private final Clock clock;
    private final ZoneId zone;

    @Autowired
    public CampaignCancellationServiceImpl(CampaignRepository campaigns, CancellationRepository cancellations,
                                           ProfileWarningRepository warnings, NotificationWritePort notifications,
                                           AuditLogger audit, CampaignOutbox outbox, IdempotencyService idempotency,
                                           CancellationDisputeGateway disputes,
                                           @Value("${flavors.campaign.zone:Asia/Beirut}") String zone) {
        this(campaigns, cancellations, warnings, notifications, audit, outbox, idempotency, disputes, Clock.systemUTC(),
                ZoneId.of(zone));
    }

    CampaignCancellationServiceImpl(CampaignRepository campaigns, CancellationRepository cancellations,
                                    ProfileWarningRepository warnings, NotificationWritePort notifications,
                                    AuditLogger audit, CampaignOutbox outbox, IdempotencyService idempotency,
                                    CancellationDisputeGateway disputes, Clock clock, ZoneId zone) {
        this.campaigns = campaigns;
        this.cancellations = cancellations;
        this.warnings = warnings;
        this.notifications = notifications;
        this.audit = audit;
        this.outbox = outbox;
        this.idempotency = idempotency;
        this.disputes = disputes;
        this.clock = clock;
        this.zone = zone;
    }

    @Override
    public CancelCampaignResponse cancel(Side side, long userId, long campaignId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new ValidationFailedException("Idempotency-Key",
                    "Send an Idempotency-Key header of 1 to " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters.");
        }
        // One transaction holds the key, the campaign lock, every row and the outbox rows (the idempotency service opens
        // it): a retry of a completed request gets the stored answer and changes nothing. A request that needs the
        // dispute process commits its audit entry and a stored "dispute required" answer, and is refused below.
        CancelCampaignResponse response = idempotency.execute("campaign-cancel:" + userId, idempotencyKey,
                "campaign:" + campaignId, () -> decide(side, userId, campaignId), CancelCampaignResponse.class);
        if (response.disputeRequired()) {
            // Only reachable when no gateway takes the request (the real one, DisputeOpener, always does).
            throw new CancellationRequiresDisputeException("Work on this campaign has started, so a cancellation goes "
                    + "through the dispute process, which could not take it now, so nothing was cancelled. "
                    + "Your request was recorded.");
        }
        return response;
    }

    private CancelCampaignResponse decide(Side side, long userId, long campaignId) {
        Campaign campaign = lockOf(side, userId, campaignId);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        LocalDate today = LocalDate.ofInstant(now, zone);
        CampaignStatus before = campaign.getStatus();
        CancellationRules.Plan plan = CancellationRules.plan(campaign, side, today);

        switch (plan.kind()) {
            case BLOCKED -> throw new CampaignCancellationException(plan.message());
            case NEEDS_DISPUTE -> {
                return routeToDispute(campaign, side, userId, before, plan, now);
            }
            case CANCEL -> {
                return cancel(campaign, side, userId, before, plan, now);
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private CancelCampaignResponse cancel(Campaign campaign, Side side, long userId, CampaignStatus before,
                                          CancellationRules.Plan plan, Instant now) {
        Cancellation cancellation = cancellations.saveAndFlush(new Cancellation(campaign.getId(), userId, plan.stage(),
                plan.outcome(), now));
        campaign.cancel(now);
        campaigns.save(campaign);
        outbox.statusChanged(campaign, before, now);

        // The money, as commands decided under this lock and committed with it (saga S6, S1b).
        if (plan.closePaymentWindow()) {
            outbox.closePaymentWindow(campaign, "CANCELLED");
        }
        if (plan.refundReason() != null) {
            outbox.refundEscrowForCancellation(campaign, plan.refundReason(), cancellation.getId());
        }

        boolean warned = plan.warnCanceller();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("cancellationId", cancellation.getId());
        details.put("cancelledBy", userId);
        details.put("side", side.name());
        details.put("previousStatus", before.name());
        details.put("stage", plan.stage().name());
        details.put("outcome", plan.outcome().name());
        details.put("warningIssued", warned);
        details.put("stateVersion", campaign.getStateVersion());
        audit.record("CAMPAIGN_CANCELLED", "campaign", campaign.getId(), details);

        if (warned) {
            String reason = "Cancelled campaign " + campaign.getName() + " after it was accepted (" + plan.stage() + ").";
            warnings.save(new ProfileWarning(userId, campaign.getId(), reason));
            audit.record("PROFILE_WARNING_ISSUED", "campaign", campaign.getId(),
                    Map.of("userId", userId, "side", side.name(), "stage", plan.stage().name()));
        }
        notifyBoth(campaign, side, plan);
        boolean refundPending = plan.refundReason() != null;
        return new CancelCampaignResponse(campaign.getId(), campaign.getStatus().name(), plan.stage().name(),
                plan.outcome().name(), warned, refundPending, cancellation.getId());
    }

    /**
     * Work started (FR-F9.3, EX-F8.1.1). The dispute process (EEC-54) takes the request: the gateway opens the dispute
     * (status DISPUTED, the payment frozen), and the cancellation is recorded as WORK_STARTED / DISPUTE_OPENED. A gateway
     * that cannot take it leaves the request recorded (audit) and answered "dispute required", which the caller turns into
     * a 409.
     */
    private CancelCampaignResponse routeToDispute(Campaign campaign, Side side, long userId, CampaignStatus before,
                                                  CancellationRules.Plan plan, Instant now) {
        if (disputes.openDisputeForCancellation(campaign, userId, now)) {
            Cancellation cancellation = cancellations.saveAndFlush(new Cancellation(campaign.getId(), userId,
                    CancellationStage.WORK_STARTED, CancellationOutcome.DISPUTE_OPENED, now));
            audit.record("CAMPAIGN_CANCELLATION_DISPUTED", "campaign", campaign.getId(), Map.of(
                    "cancellationId", cancellation.getId(), "cancelledBy", userId, "side", side.name(),
                    "previousStatus", before.name(), "workStartedBecause", plan.workStartedBecause()));
            notifyBoth(campaign, side, plan);
            return new CancelCampaignResponse(campaign.getId(), campaign.getStatus().name(),
                    CancellationStage.WORK_STARTED.name(), CancellationOutcome.DISPUTE_OPENED.name(), false, false,
                    cancellation.getId());
        }
        audit.record("CAMPAIGN_CANCELLATION_REQUESTED_AFTER_WORK_STARTED", "campaign", campaign.getId(), Map.of(
                "requestedBy", userId, "side", side.name(), "status", before.name(),
                "workStartedBecause", plan.workStartedBecause(), "result", "REFUSED_NO_DISPUTE_PROCESS"));
        return new CancelCampaignResponse(campaign.getId(), campaign.getStatus().name(),
                CancellationStage.WORK_STARTED.name(), CancelCampaignResponse.DISPUTE_REQUIRED, false, false, null);
    }

    @Override
    @Transactional(readOnly = true)
    public CancellationOptionsResponse options(Side side, long userId, long campaignId) {
        Campaign campaign = campaigns.findById(campaignId).filter(c -> visibleTo(c, side, userId))
                .orElseThrow(CampaignNotFoundException::new);
        LocalDate today = LocalDate.ofInstant(clock.instant(), zone);
        CancellationOptionsResponse.Cancelled cancelled = cancellations.findFirstByCampaignIdOrderByIdDesc(campaignId)
                .map(c -> new CancellationOptionsResponse.Cancelled(
                        c.getCancelledBy().equals(campaign.getBrandId()) ? "BRAND" : "CREATOR", c.getStage().name(),
                        c.getOutcome().name(), c.getCreatedAt(),
                        campaign.getMoneyOutcome() == Campaign.MoneyOutcome.REFUNDED))
                .orElse(null);
        CancellationRules.Plan plan = CancellationRules.plan(campaign, side, today);
        boolean canExtend = side == Side.BRAND && !campaign.isPostingExtensionUsed()
                && CancellationRules.noProofByDeadline(campaign, today);
        return switch (plan.kind()) {
            case CANCEL -> new CancellationOptionsResponse(true, plan.stage().name(), plan.outcome().name(),
                    plan.warnCanceller(), null, canExtend, campaign.isPostingExtensionUsed(),
                    campaign.getLastPostingDate(), cancelled);
            // Cancelling is allowed: it opens a dispute (the message says so), it does not cancel the campaign itself.
            case NEEDS_DISPUTE -> new CancellationOptionsResponse(true, plan.stage().name(),
                    plan.outcome().name(), false, plan.message(), canExtend,
                    campaign.isPostingExtensionUsed(), campaign.getLastPostingDate(), cancelled);
            case BLOCKED -> new CancellationOptionsResponse(false, null, null, false, plan.message(), false,
                    campaign.isPostingExtensionUsed(), campaign.getLastPostingDate(), cancelled);
        };
    }

    @Override
    @Transactional
    public PostingExtensionResponse extendPostingDate(long brandId, long campaignId, LocalDate newLastPostingDate) {
        Campaign campaign = campaigns.findByIdForUpdate(campaignId).filter(c -> visibleTo(c, Side.BRAND, brandId))
                .orElseThrow(CampaignNotFoundException::new);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        LocalDate today = LocalDate.ofInstant(now, zone);
        if (campaign.isReleaseAuthorized() || !CancellationRules.noProofByDeadline(campaign, today)) {
            throw new CampaignCancellationException("The posting date can only be extended when no proof arrived by the "
                    + "last posting date.");
        }
        if (campaign.isPostingExtensionUsed()) {
            throw new CampaignCancellationException("The posting date was already extended once; it cannot be extended "
                    + "again.");
        }
        if (!newLastPostingDate.isAfter(today)) {
            throw new ValidationFailedException("lastPostingDate", "Choose a date after today.");
        }
        if (newLastPostingDate.isAfter(today.plusDays(MAX_POSTING_EXTENSION_DAYS))) {
            throw new ValidationFailedException("lastPostingDate",
                    "The new date can be at most " + MAX_POSTING_EXTENSION_DAYS + " days from today.");
        }
        LocalDate old = campaign.getLastPostingDate();
        campaign.extendPostingDate(newLastPostingDate, now);
        campaigns.save(campaign);
        audit.record("POSTING_DATE_EXTENDED", "campaign", campaign.getId(), Map.of(
                "extendedBy", brandId, "oldLastPostingDate", old.toString(),
                "newLastPostingDate", newLastPostingDate.toString()));
        notifications.save(new Notification(campaign.getCreatorId(), campaign.getId(), Notification.POSTING_DATE_EXTENDED,
                "The brand extended the last posting date of campaign " + campaign.getName() + " to "
                        + newLastPostingDate + "."));
        return new PostingExtensionResponse(campaign.getId(), newLastPostingDate, true);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProfileWarningResponse> warnings(long userId) {
        return warnings.findByUserIdOrderByCreatedAtDescIdDesc(userId).stream()
                .map(w -> new ProfileWarningResponse(w.getCampaignId(), w.getReason(), w.getCreatedAt())).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<CreatorWarningResponse> creatorWarnings(long creatorId) {
        return warnings.findCreatorWarnings(creatorId).stream().map(w -> new CreatorWarningResponse(w.getCreatedAt()))
                .toList();
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private Campaign lockOf(Side side, long userId, long campaignId) {
        return campaigns.findByIdForUpdate(campaignId).filter(c -> visibleTo(c, side, userId))
                .orElseThrow(CampaignNotFoundException::new);
    }

    /** Another brand's campaign, or one the creator was never sent, looks the same as no campaign (ids can't be probed). */
    private static boolean visibleTo(Campaign campaign, Side side, long userId) {
        return side == Side.BRAND ? campaign.getBrandId().equals(userId) : campaign.visibleToCreator(userId);
    }

    private void notifyBoth(Campaign campaign, Side side, CancellationRules.Plan plan) {
        String who = side == Side.BRAND ? "the brand" : "the creator";
        String what = switch (plan.outcome()) {
            case NO_CHARGE -> "Nothing was charged.";
            case FULL_REFUND -> "The brand's payment is being refunded in full.";
            case DISPUTE_OPENED -> "Work had started, so it goes to the dispute process.";
        };
        String message = "Campaign " + campaign.getName() + " was cancelled by " + who + ". " + what;
        notifications.save(new Notification(campaign.getBrandId(), campaign.getId(), Notification.CAMPAIGN_CANCELLED,
                message));
        if (sentToCreator(campaign)) {
            notifications.save(new Notification(campaign.getCreatorId(), campaign.getId(),
                    Notification.CAMPAIGN_CANCELLED, message));
        }
    }

    /** A draft was never sent: the creator it names knows nothing about it. */
    private static boolean sentToCreator(Campaign campaign) {
        return campaign.getCreatorId() != null && campaign.getSentAt() != null;
    }
}
