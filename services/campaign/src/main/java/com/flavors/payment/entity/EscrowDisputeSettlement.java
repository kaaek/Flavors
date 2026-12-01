package com.flavors.payment.entity;

import com.flavors.util.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;
import java.util.Objects;
import org.hibernate.annotations.CreationTimestamp;

/**
 * What payment decided from {@code SettleDispute} (table {@code escrow_dispute_settlement}, V16; design saga S8). The
 * amounts are computed once, here, and read from the row ever after: the creator's share
 * {@code S = amount x percent} (HALF_UP), the fee {@code 15% of S} (the fee applies to the share only, FR-F8.5), the
 * creator's net {@code S - fee} and the refund {@code amount - S}. The parts always add up to the escrow.
 */
@Entity
public class EscrowDisputeSettlement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false, unique = true)
    private Long escrowId;

    @Column(nullable = false, updatable = false, unique = true)
    private Long disputeId;

    @Column(nullable = false, updatable = false)
    private short creatorSharePercent;

    @Column(nullable = false, updatable = false)
    private long shareCents;

    @Column(nullable = false, updatable = false)
    private long feeCents;

    @Column(nullable = false, updatable = false)
    private long creatorNetCents;

    @Column(nullable = false, updatable = false)
    private long refundedCents;

    @Column(nullable = false, updatable = false)
    private Instant decidedAt;

    private Instant settledAt;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    /** For JPA only. */
    protected EscrowDisputeSettlement() {
    }

    public EscrowDisputeSettlement(long escrowId, long disputeId, int creatorSharePercent, long escrowAmountCents,
                                   Instant decidedAt) {
        if (creatorSharePercent < 0 || creatorSharePercent > 100) {
            throw new IllegalArgumentException("The creator's share is 0 to 100 percent.");
        }
        Money amount = Money.ofCents(escrowAmountCents);
        Money share = amount.percent(creatorSharePercent);
        Money fee = share.percent(15);
        this.escrowId = escrowId;
        this.disputeId = disputeId;
        this.creatorSharePercent = (short) creatorSharePercent;
        this.shareCents = share.cents();
        this.feeCents = fee.cents();
        this.creatorNetCents = share.minus(fee).cents();
        this.refundedCents = amount.minus(share).cents();
        this.decidedAt = Objects.requireNonNull(decidedAt);
    }

    /** Both halves are confirmed and the escrow carries the final amounts. */
    public void markSettled(Instant now) {
        if (settledAt == null) {
            settledAt = Objects.requireNonNull(now);
        }
    }

    public boolean isSettled() {
        return settledAt != null;
    }

    public Long getId() {
        return id;
    }

    public Long getEscrowId() {
        return escrowId;
    }

    public Long getDisputeId() {
        return disputeId;
    }

    public int getCreatorSharePercent() {
        return creatorSharePercent;
    }

    public long getShareCents() {
        return shareCents;
    }

    public long getFeeCents() {
        return feeCents;
    }

    public long getCreatorNetCents() {
        return creatorNetCents;
    }

    public long getRefundedCents() {
        return refundedCents;
    }

    public Instant getDecidedAt() {
        return decidedAt;
    }

    public Instant getSettledAt() {
        return settledAt;
    }
}
