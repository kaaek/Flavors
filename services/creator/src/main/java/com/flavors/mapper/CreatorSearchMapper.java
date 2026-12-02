package com.flavors.mapper;

import com.flavors.dto.CreatorSearchResult;
import com.flavors.platform.analytics.Roi;
import com.flavors.repository.CreatorSearchRow;
import com.flavors.repository.CreatorSearchRow.PreviousResults;
import java.math.BigDecimal;
import org.springframework.stereotype.Component;

@Component
public class CreatorSearchMapper {

    /**
     * Previous ROI and redemptions come from the creator's completed campaigns taken together; both are
     * null without one. ROI uses the shared {@link Roi}, so it agrees with the analytics screens.
     */
    public CreatorSearchResult toResult(CreatorSearchRow row) {
        PreviousResults p = row.previous();
        BigDecimal roi = p == null ? null : Roi.campaignPercent(p.redemptions(), p.revenueCents(),
                p.agreedCents(), p.refundedCents(), p.discountCents());
        Long redemptions = p == null ? null : p.redemptions();
        return new CreatorSearchResult(row.creatorId(), row.displayName(), row.foodCategory(), row.location(),
                row.platform(), row.followers(), row.engagementRate(), row.priceMinCents(), row.priceMaxCents(),
                roi, redemptions, row.storefrontSlug(), row.saved());
    }
}
