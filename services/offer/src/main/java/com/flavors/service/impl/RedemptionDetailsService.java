package com.flavors.service.impl;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.repository.OfferBrandReader;
import com.flavors.repository.OfferClaimRepository;
import com.flavors.repository.RedemptionRepository;
import com.flavors.repository.RedemptionRepository.BranchTotals;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The redemption details of one campaign for the brand's results page (EEC-51), read on every call so a new redemption
 * shows at the next refresh. Only accepted redemptions are in the {@code redemption} table: refused scans go to
 * {@code scan_failure} and are never counted here (EX-F13.1.2).
 */
@Service
public class RedemptionDetailsService {

    /** How many of the latest redemptions the brand's list shows. */
    static final int RECENT_LIMIT = 50;

    private final RedemptionRepository redemptions;
    private final OfferClaimRepository claims;
    private final OfferBrandReader brands;
    private final ClaimPhonePrivacy privacy;

    RedemptionDetailsService(RedemptionRepository redemptions, OfferClaimRepository claims, OfferBrandReader brands,
                             ClaimPhonePrivacy privacy) {
        this.redemptions = redemptions;
        this.claims = claims;
        this.brands = brands;
        this.privacy = privacy;
    }

    /** One snapshot, so the branch totals and the list agree with each other. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public InternalOffersV1.RedemptionDetails details(long campaignId) {
        List<BranchTotals> totals = redemptions.totalsByBranch(campaignId);
        var recent = redemptions.findRecent(campaignId, PageRequest.of(0, RECENT_LIMIT));

        Set<Long> branchIds = new HashSet<>();
        totals.forEach(branch -> branchIds.add(branch.getBranchId()));
        recent.forEach(row -> branchIds.add(row.getBranchId()));
        Map<Long, String> names = brands.branchNames(branchIds);

        var branches = totals.stream().map(branch -> new InternalOffersV1.BranchTotal(branch.getBranchId(),
                names.get(branch.getBranchId()), branch.getRedemptions(), branch.getRevenueCents(),
                branch.getDiscountCents())).toList();
        var rows = recent.stream().map(row -> new InternalOffersV1.RedemptionRow(row.getRedeemedAt(),
                row.getBranchId(), names.get(row.getBranchId()), row.getBillCents(), row.getDiscountCents(),
                privacy.masked(row.getPhoneEnc()))).toList();
        return new InternalOffersV1.RedemptionDetails(claims.countIssuedForCampaign(campaignId), branches, rows);
    }
}
