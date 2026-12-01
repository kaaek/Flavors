package com.flavors.campaign.entity;

import com.flavors.campaign.api.CampaignStatus;
import jakarta.persistence.CascadeType;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.hibernate.annotations.CreationTimestamp;

/**
 * A campaign (table {@code campaign}, V3), with the branches it runs at ({@code campaign_branch}) and
 * its deliverables ({@code campaign_deliverable}).
 *
 * <p>This class maps the columns the stories so far use: the portfolio reads a few of them, the brand's
 * create-and-send story (EEC-40) writes the draft and sends it, the creator's answer (EEC-43) moves
 * the status on, and delivery proof (EEC-46) records the submission and Timer C. The later stories
 * (payment release, disputes...) add the other columns and methods.
 */
@Entity
public class Campaign {

    /**
     * Timer A (FR-F4.5): the whole negotiation has this long from the moment the request was sent. The creator
     * has to answer, and if she counters, the brand has to approve or decline, before the deadline. After
     * that the request expires and nothing is charged.
     */
    public static final Duration RESPONSE_WINDOW = Duration.ofDays(3);

    /** Timer B: how long the brand has to pay once the campaign is agreed (FR-F4.6). */
    public static final Duration PAYMENT_WINDOW = Duration.ofDays(3);

    /** Same as {@code name varchar(150)} in V3. */
    public static final int MAX_NAME_LENGTH = 150;

    /** The content_requirements column has no length limit in the database, so the entity sets one. */
    public static final int MAX_CONTENT_REQUIREMENTS_LENGTH = 2000;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long brandId;

    /** Empty while the campaign is a draft. */
    private Long creatorId;

    @Column(nullable = false, length = 150)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private CampaignStatus status;

    /** The brand's budget: what it offers the creator, in cents. Empty in a draft that has none yet. */
    private Long priceOfferedCents;

    /** What is actually paid to the creator; set when she accepts (or the brand approves her counter-offer). */
    private Long agreedPriceCents;

    private LocalDate startDate;

    private LocalDate lastPostingDate;

    /** The brand may move the last posting date once (FR-F9.4); set by {@link #extendPostingDate}. */
    @Column(nullable = false)
    private boolean postingExtensionUsed;

    private String contentRequirements;

    /** Part of the terms: a final proof needs at least one screenshot (FR-F5.1). */
    @Column(nullable = false)
    private boolean screenshotsRequired;

    /** When the brand sent the request; empty for a draft. */
    private Instant sentAt;

    /** Timer A: {@link #sentAt} + {@link #RESPONSE_WINDOW}. */
    private Instant responseDeadline;

    private Instant brandResponseDeadline;
    private Instant reconfirmationDeadline;

    /** When the creator accepted directly or re-confirmed the approved terms. */
    private Instant acceptedAt;

    /** Timer B: {@link #acceptedAt} + {@link #PAYMENT_WINDOW}. */
    private Instant paymentDeadline;

    /** Timer C: five days after the latest final proof submission. */
    private Instant proofReviewDeadline;

    @Column(nullable = false)
    private short correctionRoundsUsed;

    // ---- EEC-95 P2b money-flow columns (V15): what campaign decided, so payment only has to execute --------------------

    /** +1 on every status change and every money-intent change; commands and events carry it (stale ones are dropped). */
    @Column(nullable = false)
    private long stateVersion;

    /** The charge whose payment activated the campaign (activation is idempotent per charge). */
    private Long activatedChargeTxnId;

    /** Release authorization is irrevocable: once set, the campaign refuses everything except COMPLETED. */
    private Instant releaseAuthorizedAt;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private ReleaseSource releaseSource;

    private Long releaseReviewId;

    private Long releaseSubmissionId;

    /** The final proof campaign accepted (saga S2), and its round. */
    private Long currentSubmissionId;

    private Short currentSubmissionRound;

    private String removedReason;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private MoneyOutcome moneyOutcome;

    @ElementCollection
    @CollectionTable(name = "campaign_branch", joinColumns = @JoinColumn(name = "campaign_id"))
    @Column(name = "branch_id", nullable = false)
    private Set<Long> branchIds = new HashSet<>();

    // nullable = false makes Hibernate insert the row with its campaign_id at once, instead of inserting it
    // empty and updating it after (the column is NOT NULL).
    @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "campaign_id", nullable = false)
    private List<CampaignDeliverable> deliverables = new ArrayList<>();

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    /** For JPA only. */
    protected Campaign() {
    }

    /** A new, empty draft. Fill it with {@link #saveDraft}. */
    public Campaign(Long brandId, String name, Instant now) {
        this.brandId = brandId;
        this.name = name;
        this.status = CampaignStatus.DRAFT;
        this.updatedAt = now;
    }

    public void remove(String reason, Instant now) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("A removal reason is required.");
        }

        if (status == CampaignStatus.REMOVED) {
            throw new IllegalStateException("Campaign is already removed.");
        }

        if (status != CampaignStatus.AWAITING_CREATOR_RECONFIRMATION
                && status != CampaignStatus.AWAITING_PAYMENT
                && status != CampaignStatus.ACTIVE
                && status != CampaignStatus.PROOF_SUBMITTED
                && status != CampaignStatus.CORRECTIONS_REQUESTED
                && status != CampaignStatus.COMPLETED) {
            throw new IllegalStateException("Campaign cannot be removed in its current state.");
        }

        if (isReleaseAuthorized() && status != CampaignStatus.COMPLETED) {
            throw new IllegalStateException("Escrow release is already authorized.");
        }

        status = CampaignStatus.REMOVED;
        removedReason = reason.trim();
        proofReviewDeadline = null;
        updatedAt = now;
        stateVersion++;
    }

    /**
     * Replaces everything the brand can edit while the campaign is a draft. The caller has validated
     * the values; a draft may leave all but the name empty.
     */
    public void saveDraft(String name, Long creatorId, Long priceOfferedCents, LocalDate startDate,
                          LocalDate lastPostingDate, String contentRequirements, boolean screenshotsRequired,
                          Collection<Long> branchIds, Collection<CampaignDeliverable> deliverables, Instant now) {
        requireDraft();
        this.name = name;
        this.creatorId = creatorId;
        this.priceOfferedCents = priceOfferedCents;
        this.startDate = startDate;
        this.lastPostingDate = lastPostingDate;
        this.contentRequirements = contentRequirements;
        this.screenshotsRequired = screenshotsRequired;
        this.branchIds.retainAll(branchIds);
        this.branchIds.addAll(branchIds);
        this.deliverables.clear();
        this.deliverables.addAll(deliverables);
        this.updatedAt = now;
    }

    /**
     * Sends the request: the creator now has {@link #RESPONSE_WINDOW} to answer (Timer A). The caller has
     * checked that the campaign is complete.
     */
    public void send(Instant now) {
        requireDraft();
        this.status = CampaignStatus.AWAITING_CREATOR_RESPONSE;
        this.sentAt = now;
        this.responseDeadline = now.plus(RESPONSE_WINDOW);
        this.updatedAt = now;
    }

    /**
     * FR-F1.10: only a completed campaign can be reviewed. Completion includes every settled dispute, whatever the
     * split. Cancelled and removed campaigns are never eligible, even when the brand was refunded.
     */
    public boolean isReviewEligible() {
        return status == CampaignStatus.COMPLETED;
    }

    /** The creator accepts the request as the brand wrote it (FR-F4.1, FR-F4.6). */
    public void accept(Instant now) {
        requireStatus(CampaignStatus.AWAITING_CREATOR_RESPONSE);
        requireBeforeDeadline(now);
        this.agreedPriceCents = Objects.requireNonNull(priceOfferedCents);
        startPaymentPeriod(now);
    }

    /** The creator rejects the request: the campaign does not start (EX-F4.1.1). */
    public void reject(Instant now) {
        requireStatus(CampaignStatus.AWAITING_CREATOR_RESPONSE);
        requireBeforeDeadline(now);
        this.status = CampaignStatus.REJECTED;
        this.updatedAt = now;
    }

    /** The creator made her one counter-offer; the brand now has to decide (FR-F4.2). */
    public void submitCounterOffer(Instant now) {
        requireStatus(CampaignStatus.AWAITING_CREATOR_RESPONSE);
        requireBeforeDeadline(now);
        this.status = CampaignStatus.COUNTERED;
        this.brandResponseDeadline = now.plus(RESPONSE_WINDOW);
        this.updatedAt = now;
    }

    /** Brand approval records the approved price and opens the creator's re-confirmation window. */
    public void approveCounterOffer(Long counterPriceCents, Instant now) {
        requireStatus(CampaignStatus.COUNTERED);
        requireBeforeNegotiationDeadline(now);
        if (counterPriceCents == null || counterPriceCents < 0) {
            throw new IllegalArgumentException("Counter-offer price must be non-negative.");
        }
        this.agreedPriceCents = counterPriceCents;
        this.reconfirmationDeadline = now.plus(RESPONSE_WINDOW);
        this.status = CampaignStatus.AWAITING_CREATOR_RECONFIRMATION;
        this.updatedAt = now;
    }

    public void confirmCounterOffer(Instant now) {
        requireStatus(CampaignStatus.AWAITING_CREATOR_RECONFIRMATION);
        requireBeforeNegotiationDeadline(now);
        startPaymentPeriod(now);
    }

    public void refuseCounterOffer(Instant now) {
        requireStatus(CampaignStatus.AWAITING_CREATOR_RECONFIRMATION);
        requireBeforeNegotiationDeadline(now);
        this.status = CampaignStatus.DECLINED;
        this.updatedAt = now;
    }

    /** The provider confirmed the payment in time: the offer goes live (FR-F7.4). */
    public void activate(Instant now) {
        requireStatus(CampaignStatus.AWAITING_PAYMENT);
        this.status = CampaignStatus.ACTIVE;
        this.updatedAt = now;
    }

    /** Timer B ran out (FR-F7.6): the accepted request expires and nothing is charged. */
    public void expirePayment(Instant now) {
        requireStatus(CampaignStatus.AWAITING_PAYMENT);
        if (paymentDeadline == null || paymentDeadline.isAfter(now)) {
            throw new IllegalStateException("The payment deadline has not passed.");
        }
        this.status = CampaignStatus.EXPIRED;
        this.updatedAt = now;
        this.stateVersion++;
    }

    /** True while the brand may still pay: Timer B has not run out. */
    public boolean isPaymentWindowOpen(Instant now) {
        return paymentDeadline != null && paymentDeadline.isAfter(now);
    }

    /** The brand declines the counter-offer: the request closes as Declined (FR-F4.4). */
    public void declineCounterOffer(Instant now) {
        requireStatus(CampaignStatus.COUNTERED);
        requireBeforeNegotiationDeadline(now);
        this.status = CampaignStatus.DECLINED;
        this.updatedAt = now;
    }

    /**
     * The current negotiation window elapsed without a decision. The request ends without a charge.
     */
    public void expireResponse(Instant now) {
        Instant deadline = negotiationDeadline();
        if (deadline == null || deadline.isAfter(now)) {
            throw new IllegalStateException("The response deadline has not passed.");
        }
        this.status = CampaignStatus.EXPIRED;
        this.updatedAt = now;
    }

    public Instant negotiationDeadline() {
        return switch (status) {
            case AWAITING_CREATOR_RESPONSE -> responseDeadline;
            case COUNTERED -> brandResponseDeadline;
            case AWAITING_CREATOR_RECONFIRMATION -> reconfirmationDeadline;
            default -> null;
        };
    }

    public Instant getBrandResponseDeadline() {
        return brandResponseDeadline;
    }

    public Instant getReconfirmationDeadline() {
        return reconfirmationDeadline;
    }

    private void requireBeforeNegotiationDeadline(Instant now) {
        Instant deadline = negotiationDeadline();
        if (deadline == null || !deadline.isAfter(now)) {
            throw new IllegalStateException("The negotiation deadline has passed.");
        }
    }

    /** Swaps in the deliverables of an approved counter-offer. */
    public void replaceDeliverables(Collection<CampaignDeliverable> newDeliverables) {
        this.deliverables.clear();
        this.deliverables.addAll(newDeliverables);
    }

    public boolean isDraft() {
        return status == CampaignStatus.DRAFT;
    }

    private void startPaymentPeriod(Instant now) {
        Objects.requireNonNull(now);
        this.acceptedAt = now;
        this.paymentDeadline = now.plus(PAYMENT_WINDOW);
        this.status = CampaignStatus.AWAITING_PAYMENT;
        this.updatedAt = now;
    }

    private void requireBeforeDeadline(Instant now) {
        if (responseDeadline == null || !responseDeadline.isAfter(now)) {
            throw new IllegalStateException("The creator response deadline has passed.");
        }
    }

    private void requireStatus(CampaignStatus expected) {
        if (status != expected) {
            throw new IllegalStateException("Campaign is not in the required status.");
        }
    }

    private void requireDraft() {
        if (!isDraft()) {
            throw new IllegalStateException("Campaign " + id + " is " + status + ", not a draft");
        }
    }

    public Long getId() {
        return id;
    }

    public String getRemovedReason() {
        return removedReason;
    }

    public Long getBrandId() {
        return brandId;
    }

    public Long getCreatorId() {
        return creatorId;
    }

    public String getName() {
        return name;
    }

    public CampaignStatus getStatus() {
        return status;
    }

    public Long getPriceOfferedCents() {
        return priceOfferedCents;
    }

    public Long getAgreedPriceCents() {
        return agreedPriceCents;
    }

    public LocalDate getStartDate() {
        return startDate;
    }

    public LocalDate getLastPostingDate() {
        return lastPostingDate;
    }

    public boolean isPostingExtensionUsed() {
        return postingExtensionUsed;
    }

    public String getContentRequirements() {
        return contentRequirements;
    }

    public boolean isScreenshotsRequired() {
        return screenshotsRequired;
    }

    public Instant getSentAt() {
        return sentAt;
    }

    public Instant getResponseDeadline() {
        return responseDeadline;
    }

    public Instant getAcceptedAt() {
        return acceptedAt;
    }

    public Instant getPaymentDeadline() {
        return paymentDeadline;
    }

    public Set<Long> getBranchIds() {
        return Set.copyOf(branchIds);
    }

    public List<CampaignDeliverable> getDeliverables() {
        return List.copyOf(deliverables);
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    /**
     * The creator's campaign pages' rule (Architecture section 16): a draft that already names her is not hers to see
     * until it is sent, so it answers 404 like someone else's campaign or an unknown id.
     */
    public boolean visibleToCreator(long creatorId) {
        return status != CampaignStatus.DRAFT && this.creatorId != null && this.creatorId.equals(creatorId);
    }

    /** The first version is round 1; each accepted correction request opens one later round. */
    public int currentProofRound() {
        return correctionRoundsUsed + 1;
    }

    /** Saga S2: the proof service sent the final proof of the open round and campaign accepts it. Timer C starts now. */
    public void acceptProofSubmission(long submissionId, int round, Instant now, Instant reviewDeadline) {
        status = CampaignStatus.PROOF_SUBMITTED;
        proofReviewDeadline = reviewDeadline;
        currentSubmissionId = submissionId;
        currentSubmissionRound = (short) round;
        updatedAt = now;
        stateVersion++;
    }

    /** Where a release may be authorized from. */
    public enum ReleaseSource { APPROVAL, TIMER_C }

    /** How the money ended. REFUNDED is set by cancellation (EEC-55) and removal (EEC-57) too; SPLIT only by a dispute (EEC-54). */
    public enum MoneyOutcome { RELEASED, REFUNDED, SPLIT }

    /**
     * Saga S3: the release is authorized, irrevocably. Only COMPLETED may follow (design section 1.1).
     *
     * @param reviewId the approving review; null for Timer C
     */
    public void authorizeRelease(ReleaseSource source, long submissionId, Long reviewId, Instant now) {
        if (releaseAuthorizedAt != null) {
            throw new IllegalStateException("The release is already authorized.");
        }
        releaseAuthorizedAt = now;
        releaseSource = source;
        releaseSubmissionId = submissionId;
        releaseReviewId = reviewId;
        updatedAt = now;
        stateVersion++;
    }

    /** True once a release was authorized: campaign refuses cancel, dispute, correction and removal from here. */
    public boolean isReleaseAuthorized() {
        return releaseAuthorizedAt != null;
    }

    /** Raises the version after a money-intent change that is not a status change (a rejection that freezes the escrow). */
    public void bumpStateVersion(Instant now) {
        stateVersion++;
        updatedAt = now;
    }

    /**
     * UC-F9.1: the campaign is cancelled (status {@code CANCELLED}, no new status). The caller (the cancellation service)
     * has applied the stage rules under the row lock; a campaign whose release is authorized never gets here.
     */
    public void cancel(Instant now) {
        if (isReleaseAuthorized()) {
            throw new IllegalStateException("The release is already authorized: the campaign cannot be cancelled.");
        }
        status = CampaignStatus.CANCELLED;
        proofReviewDeadline = null;
        updatedAt = now;
        stateVersion++;
    }

    /**
     * FR-F9.4: the brand moves the last posting date, once. The caller has checked the rules (no proof by the deadline,
     * the new date is in range). Not a money-intent change, so the version stays.
     */
    public void extendPostingDate(LocalDate newLastPostingDate, Instant now) {
        if (postingExtensionUsed) {
            throw new IllegalStateException("The posting date was already extended once.");
        }
        if (lastPostingDate == null || !newLastPostingDate.isAfter(lastPostingDate)) {
            throw new IllegalArgumentException("The new posting date must be after the current one.");
        }
        lastPostingDate = newLastPostingDate;
        postingExtensionUsed = true;
        updatedAt = now;
    }

    /**
     * Records a full escrow refund after cancellation or admin removal. Returns false for a replay of a valid
     * confirmation so the caller only records the audit and sends notifications once.
     */
    public boolean confirmEscrowRefund(CampaignStatus expectedStatus, long refundedCents, Instant now) {
        if ((expectedStatus != CampaignStatus.CANCELLED && expectedStatus != CampaignStatus.REMOVED)
                || status != expectedStatus || isReleaseAuthorized()
                || agreedPriceCents == null || agreedPriceCents != refundedCents
                || (moneyOutcome != null && moneyOutcome != MoneyOutcome.REFUNDED)) {
            throw new IllegalStateException("A refund of " + refundedCents + " cents cannot be applied to campaign "
                    + id + " in state " + status + " with money outcome " + moneyOutcome
                    + ". The money has moved; this needs a person.");
        }
        if (moneyOutcome == MoneyOutcome.REFUNDED) {
            return false;
        }
        moneyOutcome = MoneyOutcome.REFUNDED;
        bumpStateVersion(now);
        return true;
    }

    /**
     * Saga S5 (EEC-54): the brand rejected the work, or a cancellation came after work started. The campaign is DISPUTED
     * (no new status) and the money intent changes (freeze), so the version goes up; the caller writes
     * {@code FreezeEscrow} with it. Refused once the release is authorized: that is irrevocable (design Q5).
     */
    public void openDispute(Instant now) {
        if (isReleaseAuthorized()) {
            throw new IllegalStateException("The release is already authorized: no dispute can be opened.");
        }
        if (status != CampaignStatus.ACTIVE && status != CampaignStatus.PROOF_SUBMITTED
                && status != CampaignStatus.CORRECTIONS_REQUESTED) {
            throw new IllegalStateException("A dispute cannot be opened from " + status + ".");
        }
        status = CampaignStatus.DISPUTED;
        proofReviewDeadline = null;
        updatedAt = now;
        stateVersion++;
    }

    /** Saga S8: the admin decided; the money intent changes (settle), so the version goes up. The status stays DISPUTED. */
    public void decideDispute(Instant now) {
        if (status != CampaignStatus.DISPUTED) {
            throw new IllegalStateException("Only a disputed campaign can have its dispute decided.");
        }
        bumpStateVersion(now);
    }

    /**
     * Saga S8: payment confirmed the settlement. A decided and settled dispute goes to COMPLETED for any share, with the
     * money outcome {@code SPLIT} (a share between 1 and 99), {@code RELEASED} (100) or {@code REFUNDED} (0): design Q4(a).
     */
    public void completeAfterDispute(MoneyOutcome outcome, Instant now) {
        if (status != CampaignStatus.DISPUTED || moneyOutcome != null) {
            throw new IllegalStateException("Only a disputed campaign without a money outcome can be settled.");
        }
        status = CampaignStatus.COMPLETED;
        moneyOutcome = Objects.requireNonNull(outcome);
        updatedAt = now;
        stateVersion++;
    }

    /** Saga S1: the paid charge activated the campaign. */
    public void activate(Instant now, long chargeTransactionId) {
        activate(now);
        activatedChargeTxnId = chargeTransactionId;
        stateVersion++;
    }

    public long getStateVersion() {
        return stateVersion;
    }

    public Long getActivatedChargeTxnId() {
        return activatedChargeTxnId;
    }

    public Instant getReleaseAuthorizedAt() {
        return releaseAuthorizedAt;
    }

    public ReleaseSource getReleaseSource() {
        return releaseSource;
    }

    public Long getReleaseReviewId() {
        return releaseReviewId;
    }

    public Long getReleaseSubmissionId() {
        return releaseSubmissionId;
    }

    public Long getCurrentSubmissionId() {
        return currentSubmissionId;
    }

    public Short getCurrentSubmissionRound() {
        return currentSubmissionRound;
    }

    public MoneyOutcome getMoneyOutcome() {
        return moneyOutcome;
    }

    public Instant getProofReviewDeadline() {
        return proofReviewDeadline;
    }

    public int getCorrectionRoundsUsed() {
        return correctionRoundsUsed;
    }

    /** A correction request cancels Timer C; the next submission starts a fresh five-day window. */
    public void requestProofCorrections(Instant now) {
        if (status != CampaignStatus.PROOF_SUBMITTED || correctionRoundsUsed >= 2) {
            throw new IllegalStateException("Corrections require submitted proof and an unused correction round.");
        }
        correctionRoundsUsed++;
        status = CampaignStatus.CORRECTIONS_REQUESTED;
        recordProofReview(now);
    }

    public void completeAfterPayout(Instant now) {
        if (status != CampaignStatus.PROOF_SUBMITTED) {
            throw new IllegalStateException("Only a campaign awaiting payout can complete.");
        }
        status = CampaignStatus.COMPLETED;
        proofReviewDeadline = null;
        moneyOutcome = MoneyOutcome.RELEASED;
        updatedAt = now;
        stateVersion++;
    }

    /** The brand responded. UC-F7.2/UC-F8.1 own completion/dispute transitions after their effects succeed. */
    public void recordProofReview(Instant now) {
        proofReviewDeadline = null;
        updatedAt = now;
    }
}
