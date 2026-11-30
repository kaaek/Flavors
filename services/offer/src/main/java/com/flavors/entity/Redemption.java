package com.flavors.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;

/**
 * A diner's redemption at the till (table {@code redemption}, V4).
 */
@Entity
public class Redemption {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private Long claimId;

    @Column(nullable = false)
    private Long offerId;

    @Column(nullable = false)
    private Long campaignId;

    @Column(nullable = false)
    private Long creatorId;

    @Column(nullable = false)
    private Long brandId;

    @Column(nullable = false)
    private Long branchId;

    /** The bill total before the discount, as the cashier typed it. */
    @Column(nullable = false)
    private long billCents;

    @Column(nullable = false)
    private long discountCents;

    @Column(nullable = false)
    private Instant redeemedAt;

    /** For JPA only. */
    protected Redemption() {
    }

    public Redemption(long claimId, long offerId, long campaignId, long creatorId, long brandId, long branchId,
                      long billCents, long discountCents, Instant redeemedAt) {
        this.claimId = claimId;
        this.offerId = offerId;
        this.campaignId = campaignId;
        this.creatorId = creatorId;
        this.brandId = brandId;
        this.branchId = branchId;
        this.billCents = billCents;
        this.discountCents = discountCents;
        this.redeemedAt = redeemedAt;
    }

    public Long getId() {
        return id;
    }

    public Long getClaimId() {
        return claimId;
    }

    public Long getCampaignId() {
        return campaignId;
    }

    public Long getBranchId() {
        return branchId;
    }

    public long getBillCents() {
        return billCents;
    }

    public long getDiscountCents() {
        return discountCents;
    }

    public Instant getRedeemedAt() {
        return redeemedAt;
    }
}
