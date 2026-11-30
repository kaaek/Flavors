package com.flavors.repository;

import com.flavors.entity.Redemption;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RedemptionRepository extends JpaRepository<Redemption, Long> {

    /** What a campaign's redemptions add up to. */
    interface CampaignTotals {

        Long getCampaignId();

        Long getRedemptions();

        /** The bills, before the discount. */
        Long getRevenueCents();

        Long getDiscountCents();
    }

    /** One row per campaign that has at least one redemption; campaigns without any are not returned. */
    @Query("""
            select r.campaignId as campaignId, count(r) as redemptions,
                   sum(r.billCents) as revenueCents, sum(r.discountCents) as discountCents
            from Redemption r
            where r.campaignId in :campaignIds
            group by r.campaignId
            """)
    List<CampaignTotals> totalsByCampaign(@Param("campaignIds") Collection<Long> campaignIds);

    /** What one branch's redemptions of a campaign add up to (EEC-51). */
    interface BranchTotals {

        Long getBranchId();

        Long getRedemptions();

        /** The bills, before the discount. */
        Long getRevenueCents();

        Long getDiscountCents();
    }

    /** One row per branch that has at least one redemption of the campaign, in branch order. */
    @Query("""
            select r.branchId as branchId, count(r) as redemptions,
                   sum(r.billCents) as revenueCents, sum(r.discountCents) as discountCents
            from Redemption r
            where r.campaignId = :campaignId
            group by r.branchId
            order by r.branchId
            """)
    List<BranchTotals> totalsByBranch(@Param("campaignId") long campaignId);

    /** One redemption for the brand's list, with the claim's encrypted phone, which is masked before it leaves. */
    interface RecentRedemption {

        Instant getRedeemedAt();

        Long getBranchId();

        Long getBillCents();

        Long getDiscountCents();

        byte[] getPhoneEnc();
    }

    /** The campaign's redemptions, newest first; the page says how many. */
    @Query("""
            select r.redeemedAt as redeemedAt, r.branchId as branchId, r.billCents as billCents,
                   r.discountCents as discountCents, q.phoneEnc as phoneEnc
            from Redemption r join OfferClaim q on q.id = r.claimId
            where r.campaignId = :campaignId
            order by r.redeemedAt desc, r.id desc
            """)
    List<RecentRedemption> findRecent(@Param("campaignId") long campaignId, Pageable page);
}
