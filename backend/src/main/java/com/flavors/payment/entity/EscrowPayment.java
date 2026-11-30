package com.flavors.payment.entity;

import com.flavors.payment.api.EscrowStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;
import java.util.Objects;
import org.hibernate.annotations.CreationTimestamp;

/**
 * The brand's payment for one campaign, held by Flavors (table {@code escrow_payment}, V5). EEC-44 creates it
 * when the brand starts paying and moves it to HELD when the provider confirms the money. Release and refund
 * are EEC-45.
 */
@Entity
public class EscrowPayment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long campaignId;

    @Column(nullable = false, updatable = false)
    private Long creatorId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private EscrowStatus status;

    /** The campaign's agreed price in USD cents. */
    @Column(nullable = false)
    private Long amountCents;

    @Column(nullable = false)
    private Long feeCents = 0L;

    @Column(nullable = false)
    private Long creatorNetCents = 0L;

    @Column(nullable = false)
    private Long refundedCents = 0L;

    /** The payment provider the money went through, e.g. WHISH. */
    @Column(nullable = false, length = 30)
    private String provider;

    /** The reference of the latest payment attempt at the provider (unique, V5). */
    @Column(length = 100)
    private String providerPaymentId;

    private Instant heldAt;

    private Instant releasedAt;

    /** The highest campaign version whose command was applied (V15); older or equal commands are stale (design section 2). */
    @Column(nullable = false)
    private long lastCampaignVersion;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    /** For JPA only. */
    protected EscrowPayment() {
    }

    public EscrowPayment(Long campaignId, long creatorId, long amountCents, String provider, Instant now) {
        this.campaignId = campaignId;
        this.creatorId = creatorId;
        this.status = EscrowStatus.PENDING;
        this.amountCents = amountCents;
        this.provider = provider;
        this.updatedAt = now;
    }

    /** Records the reference of the attempt that is now the one the brand pays through. */
    public void attachProviderPayment(String reference, Instant now) {
        this.providerPaymentId = reference;
        this.updatedAt = now;
    }

    /** The provider confirmed the money: the escrow is HELD (FR-F7.3). */
    public void hold(Instant now) {
        if (status != EscrowStatus.PENDING) {
            throw new IllegalStateException("Escrow " + id + " is " + status + ", not PENDING");
        }
        this.status = EscrowStatus.HELD;
        this.heldAt = now;
        this.updatedAt = now;
    }

    /** Records a full refund of a charge that never entered escrow. */
    public void refundUnheldCharge(Instant now) {
        if (status != EscrowStatus.PENDING) {
            throw new IllegalStateException("An unheld charge can only be refunded from pending escrow.");
        }
        status = EscrowStatus.REFUNDED;
        refundedCents = amountCents;
        updatedAt = Objects.requireNonNull(now);
    }

    /** Freezing reserves the held balance for later dispute handling; no money moves. */
    public void freeze(Instant now) {
        if (status != EscrowStatus.HELD) {
            throw new IllegalStateException("Only held escrow can be frozen.");
        }
        updatedAt = Objects.requireNonNull(now);
        status = EscrowStatus.FROZEN;
    }

    /** Called only with an authoritative payout confirmation and the stored fee/net snapshot. */
    public void release(long fee, long net, Instant now) {
        if (status != EscrowStatus.HELD || fee < 0 || net < 0 || Math.addExact(fee, net) != getAmountCents()
                || refundedCents != 0) {
            throw new IllegalStateException("Release requires the complete held balance.");
        }
        releasedAt = Objects.requireNonNull(now);
        updatedAt = now;
        feeCents = fee;
        creatorNetCents = net;
        status = EscrowStatus.RELEASED;
    }

    /**
     * Saga S8 (EEC-54): both halves of a decided dispute are confirmed. FROZEN to RELEASED when the creator got a share,
     * to REFUNDED when she got nothing (0%: the brand is refunded in full). The amounts add up to the whole escrow
     * ({@code fee + net + refunded = amount}), so no cent is created or lost.
     */
    public void settle(long fee, long net, long refunded, Instant now) {
        if (status != EscrowStatus.FROZEN || fee < 0 || net < 0 || refunded < 0
                || Math.addExact(Math.addExact(fee, net), refunded) != getAmountCents()
                || feeCents != 0 || creatorNetCents != 0 || refundedCents != 0) {
            throw new IllegalStateException("A dispute settlement needs the whole frozen balance, split exactly.");
        }
        feeCents = fee;
        creatorNetCents = net;
        refundedCents = refunded;
        updatedAt = Objects.requireNonNull(now);
        if (net + fee > 0) {
            releasedAt = now;
            status = EscrowStatus.RELEASED;
        } else {
            status = EscrowStatus.REFUNDED;
        }
    }

    /**
     * Commands are level-triggered and versioned: one is applied only when its campaign version is higher than the last
     * applied. Returns false for a stale one (the caller acks and drops it).
     */
    public boolean isStale(long campaignVersion) {
        return campaignVersion <= lastCampaignVersion;
    }

    /** Remembers the version of a command that was applied or deliberately rejected. */
    public void acceptCampaignVersion(long campaignVersion) {
        if (campaignVersion > lastCampaignVersion) {
            lastCampaignVersion = campaignVersion;
        }
    }

    /** Records a full refund of held escrow outside dispute settlement. */
    public void refundHeldEscrow(Instant now) {
        if (status != EscrowStatus.HELD) {
            throw new IllegalStateException("Only held escrow can be refunded.");
        }

        if (refundedCents != 0 || feeCents != 0 || creatorNetCents != 0) {
            throw new IllegalStateException("Escrow funds have already been allocated.");
        }

        status = EscrowStatus.REFUNDED;
        refundedCents = amountCents;
        updatedAt = Objects.requireNonNull(now);
    }

    public long getLastCampaignVersion() {
        return lastCampaignVersion;
    }

    public Long getId() {
        return id;
    }

    public Long getCampaignId() {
        return campaignId;
    }

    public EscrowStatus getStatus() {
        return status;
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

    public long getAmountCents() {
        return Objects.requireNonNull(amountCents);
    }

    public String getProvider() {
        return provider;
    }

    public String getProviderPaymentId() {
        return providerPaymentId;
    }

    public Instant getHeldAt() {
        return heldAt;
    }

    public Instant getReleasedAt() {
        return releasedAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
