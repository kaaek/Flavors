package com.flavors.repository;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Temporary read-only portfolio totals from the offer service's redemption table. */
@Repository
public class RedemptionRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public RedemptionRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record CampaignTotals(long campaignId, long redemptions, long revenueCents, long discountCents) {
    }

    public List<CampaignTotals> totalsByCampaign(Collection<Long> campaignIds) {
        if (campaignIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT campaign_id, count(*) AS redemptions, sum(bill_cents) AS revenue_cents,
                       sum(discount_cents) AS discount_cents
                FROM redemption WHERE campaign_id IN (:campaignIds)
                GROUP BY campaign_id
                """, Map.of("campaignIds", campaignIds), (row, index) -> new CampaignTotals(
                row.getLong("campaign_id"), row.getLong("redemptions"), row.getLong("revenue_cents"),
                row.getLong("discount_cents")));
    }
}
