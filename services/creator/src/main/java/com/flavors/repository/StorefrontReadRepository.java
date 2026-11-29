package com.flavors.repository;

import com.flavors.dto.StorefrontResponse.Location;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Temporary read-only storefront queries against the shared campaign, offer and brand data. */
@Repository
public class StorefrontReadRepository {

    public record OfferCandidate(long id, long campaignId, short discountPercent, Instant expiresAt,
                                 short validDays, LocalTime validFrom, LocalTime validTo, boolean allBranches,
                                 long minPurchaseCents, Integer maxRedemptions, short perPersonLimit) {}

    private final JdbcTemplate jdbc;

    public StorefrontReadRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<OfferCandidate> findPublicCandidates(long creatorId, Instant now) {
        return jdbc.query("""
                SELECT o.id, o.campaign_id, o.discount_percent, o.expires_at, o.valid_days,
                       o.valid_from, o.valid_to, o.all_branches, o.min_purchase_cents,
                       o.max_redemptions, o.per_person_limit
                FROM offer o JOIN campaign c ON c.id = o.campaign_id
                WHERE c.creator_id = ? AND c.status = 'ACTIVE' AND o.expires_at > ?
                ORDER BY o.id DESC
                """, (row, index) -> new OfferCandidate(
                row.getLong("id"), row.getLong("campaign_id"), row.getShort("discount_percent"),
                row.getObject("expires_at", OffsetDateTime.class).toInstant(), row.getShort("valid_days"),
                row.getObject("valid_from", LocalTime.class), row.getObject("valid_to", LocalTime.class),
                row.getBoolean("all_branches"), row.getLong("min_purchase_cents"),
                row.getObject("max_redemptions", Integer.class), row.getShort("per_person_limit")),
                creatorId, now.atOffset(ZoneOffset.UTC));
    }

    public long countRedemptions(long offerId) {
        return jdbc.queryForObject("SELECT count(*) FROM redemption WHERE offer_id = ?", Long.class, offerId);
    }

    public Optional<Long> campaignBrandId(long campaignId) {
        return jdbc.query("SELECT brand_id FROM campaign WHERE id = ?",
                (row, index) -> row.getLong(1), campaignId).stream().findFirst();
    }

    public List<Location> offerBranches(long brandId, long offerId, boolean allBranches) {
        return jdbc.query("""
                SELECT b.name, b.location FROM branch b
                WHERE b.brand_id = ? AND (? OR EXISTS (
                    SELECT 1 FROM offer_branch ob WHERE ob.offer_id = ? AND ob.branch_id = b.id
                ))
                ORDER BY b.id
                """, (row, index) -> new Location(row.getString("name"), row.getString("location")),
                brandId, allBranches, offerId);
    }

    public Optional<String> brandName(long brandId) {
        return jdbc.query("SELECT business_name FROM brand WHERE user_id = ?",
                (row, index) -> row.getString(1), brandId).stream().findFirst();
    }
}
