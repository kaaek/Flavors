package com.flavors.campaign.entity;

import com.flavors.campaign.enums.DisputeOrigin;
import com.flavors.campaign.enums.DisputeStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * A dispute over one campaign's payment (UC-F8.1; tables {@code dispute} V5 and V16). One per campaign. It is opened under
 * the campaign's row lock when the brand rejects the work or a cancellation comes after work started; the payment stays
 * frozen while it is open (FR-F8.2); the admin decides the creator's share once, and the decision is final (FR-F8.6).
 *
 * <p>Both deadlines are facts shown to people, not timers: evidence is refused after three days, the admin is expected to
 * decide within seven, and nothing acts automatically when either passes (money-flow design section 1.4).
 */
@Entity
public class Dispute {

    /** Both sides may add evidence for this long after the dispute opens (FR-F8.3). */
    public static final Duration EVIDENCE_WINDOW = Duration.ofDays(3);

    /** The admin is expected to decide within this long (FR-F8.5). It does not expire the dispute. */
    public static final Duration DECISION_WINDOW = Duration.ofDays(7);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false)
    private Long campaignId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20, updatable = false)
    private DisputeOrigin origin;

    @Column(nullable = false, updatable = false)
    private Instant openedAt;

    @Column(nullable = false, updatable = false)
    private Instant evidenceDeadline;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private DisputeStatus status;

    /** 0 means a full refund to the brand; 100 means everything goes to the creator. */
    private Short creatorSharePercent;

    private Long decidedBy;

    private Instant decidedAt;

    /** Set when payment confirmed both halves of the split (V16); null while the decision is being executed. */
    private Instant settledAt;

    /** The brand's rejecting review; null when a cancellation opened the dispute. */
    @Column(updatable = false)
    private Long reviewId;

    /** The brand that rejected, or whoever cancelled. */
    @Column(updatable = false)
    private Long openedBy;

    /** For JPA only. */
    protected Dispute() {
    }

    public Dispute(long campaignId, DisputeOrigin origin, Long openedBy, Long reviewId, Instant now) {
        this.campaignId = campaignId;
        this.origin = Objects.requireNonNull(origin);
        this.openedBy = openedBy;
        this.reviewId = reviewId;
        this.openedAt = Objects.requireNonNull(now);
        this.evidenceDeadline = now.plus(EVIDENCE_WINDOW);
        this.status = DisputeStatus.OPEN;
    }

    /** Evidence is welcome while the dispute is open and the three days have not passed (FR-F8.3). */
    public boolean acceptsEvidence(Instant now) {
        return status == DisputeStatus.OPEN && now.isBefore(evidenceDeadline);
    }

    /** The admin's deadline (FR-F8.5). */
    public Instant decisionDeadline() {
        return openedAt.plus(DECISION_WINDOW);
    }

    /** The admin's decision, once. The caller has locked the campaign and checked the dispute is still open. */
    public void decide(int creatorSharePercent, long adminId, Instant now) {
        if (status != DisputeStatus.OPEN) {
            throw new IllegalStateException("A decided dispute is final.");
        }
        if (creatorSharePercent < 0 || creatorSharePercent > 100) {
            throw new IllegalArgumentException("The creator's share is 0 to 100 percent.");
        }
        this.creatorSharePercent = (short) creatorSharePercent;
        this.decidedBy = adminId;
        this.decidedAt = Objects.requireNonNull(now);
        this.status = DisputeStatus.DECIDED;
    }

    /** Payment confirmed the money of the decision (once; the same fact again changes nothing). */
    public void markSettled(Instant now) {
        if (status != DisputeStatus.DECIDED) {
            throw new IllegalStateException("Only a decided dispute can be settled.");
        }
        if (settledAt == null) {
            settledAt = Objects.requireNonNull(now);
        }
    }

    public boolean isOpen() {
        return status == DisputeStatus.OPEN;
    }

    public boolean isSettled() {
        return settledAt != null;
    }

    public Long getId() {
        return id;
    }

    public Long getCampaignId() {
        return campaignId;
    }

    public DisputeOrigin getOrigin() {
        return origin;
    }

    public Instant getOpenedAt() {
        return openedAt;
    }

    public Instant getEvidenceDeadline() {
        return evidenceDeadline;
    }

    public DisputeStatus getStatus() {
        return status;
    }

    public Integer getCreatorSharePercent() {
        return creatorSharePercent == null ? null : creatorSharePercent.intValue();
    }

    public Long getDecidedBy() {
        return decidedBy;
    }

    public Instant getDecidedAt() {
        return decidedAt;
    }

    public Instant getSettledAt() {
        return settledAt;
    }

    public Long getReviewId() {
        return reviewId;
    }

    public Long getOpenedBy() {
        return openedBy;
    }
}
