package com.flavors.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Temporary, read-only access to campaign, review and redemption data used by portfolios. */
@Repository
public class PortfolioReadRepository {

    public record CompletedCampaign(long id, String name, Long agreedPriceCents, String moneyOutcome,
                                    Integer creatorSharePercent) {}
    public record CampaignTotals(long campaignId, long redemptions, long revenueCents, long discountCents) {}
    public record CampaignReview(short rating, String text, Instant createdAt) {}

    private final NamedParameterJdbcTemplate jdbc;

    public PortfolioReadRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<CompletedCampaign> findCompletedCampaign(long creatorId, long campaignId) {
        return jdbc.query("""
                SELECT c.id, c.name, c.agreed_price_cents, c.money_outcome, d.creator_share_percent
                FROM campaign c LEFT JOIN dispute d ON d.campaign_id = c.id
                WHERE c.id = :campaignId AND c.creator_id = :creatorId AND c.status = 'COMPLETED'
                """, Map.of("campaignId", campaignId, "creatorId", creatorId),
                PortfolioReadRepository::campaign).stream().findFirst();
    }

    public List<CompletedCampaign> completedCampaignsForCreator(long creatorId) {
        return jdbc.query("""
                SELECT c.id, c.name, c.agreed_price_cents, c.money_outcome, d.creator_share_percent
                FROM campaign c LEFT JOIN dispute d ON d.campaign_id = c.id
                WHERE c.creator_id = :creatorId AND c.status = 'COMPLETED'
                ORDER BY c.id DESC
                """, Map.of("creatorId", creatorId), PortfolioReadRepository::campaign);
    }

    public List<CompletedCampaign> completedCampaignsById(List<Long> campaignIds) {
        return jdbc.query("""
                SELECT c.id, c.name, c.agreed_price_cents, c.money_outcome, d.creator_share_percent
                FROM campaign c LEFT JOIN dispute d ON d.campaign_id = c.id
                WHERE c.id IN (:campaignIds) AND c.status = 'COMPLETED'
                ORDER BY c.id DESC
                """, Map.of("campaignIds", campaignIds), PortfolioReadRepository::campaign);
    }

    public List<CampaignTotals> totalsByCampaign(List<Long> campaignIds) {
        return jdbc.query("""
                SELECT campaign_id, count(*) AS redemptions, sum(bill_cents) AS revenue_cents,
                       sum(discount_cents) AS discount_cents
                FROM redemption WHERE campaign_id IN (:campaignIds)
                GROUP BY campaign_id
                """, Map.of("campaignIds", campaignIds), (row, index) -> new CampaignTotals(
                row.getLong("campaign_id"), row.getLong("redemptions"),
                row.getLong("revenue_cents"), row.getLong("discount_cents")));
    }

    public List<CampaignReview> reviewsForCreator(long creatorId) {
        return jdbc.query("""
                SELECT r.rating, r.text, r.created_at
                FROM review r JOIN campaign c ON r.campaign_id = c.id
                WHERE c.creator_id = :creatorId
                ORDER BY r.created_at DESC
                """, Map.of("creatorId", creatorId), (row, index) -> new CampaignReview(
                row.getShort("rating"), row.getString("text"),
                row.getObject("created_at", OffsetDateTime.class).toInstant()));
    }

    private static CompletedCampaign campaign(ResultSet row, int index) throws SQLException {
        return new CompletedCampaign(row.getLong("id"), row.getString("name"),
                row.getObject("agreed_price_cents", Long.class), row.getString("money_outcome"),
                row.getObject("creator_share_percent", Integer.class));
    }
}
