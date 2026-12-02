package com.flavors.repository;

import com.flavors.dto.CreatorSearchCriteria;
import com.flavors.dto.CreatorSearchFacets;
import com.flavors.platform.analytics.Roi;
import com.flavors.util.SearchText;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Creator search as native SQL: relevance ranking and typo tolerance (pg_trgm) don't fit JPQL.
 * The SQL text is built only from fixed fragments; every value the user typed is a bound
 * parameter, so there is no injection path.
 */
@Repository
public class CreatorSearchRepository {

    /** word_similarity() at or above this counts as a typo-tolerant match ("burgr", "beyrout"). */
    private static final double FUZZY_THRESHOLD = 0.3;

    /**
     * The creator's results over all their COMPLETED campaigns (only completed campaigns count, as for
     * portfolios and reviews): redemptions, the bills before discount, and the parts of the cost. This
     * reads campaign, dispute and redemption rows on the shared database, the temporary read listed for
     * creator discovery in docs/Architecture.md. The refund per campaign mirrors {@link Roi#refundedCents}.
     * Sums are cast back to bigint because sum(bigint) is numeric.
     */
    private static final String PREVIOUS_RESULTS = """
                    SELECT count(*) AS campaigns,
                           COALESCE(sum(k.redemptions), 0)::bigint AS redemptions,
                           COALESCE(sum(k.revenue), 0)::bigint AS revenue_cents,
                           COALESCE(sum(k.agreed), 0)::bigint AS agreed_cents,
                           COALESCE(sum(k.refunded), 0)::bigint AS refunded_cents,
                           COALESCE(sum(k.discount), 0)::bigint AS discount_cents
                    FROM (
                        SELECT COALESCE(c.agreed_price_cents, 0) AS agreed,
                               CASE WHEN c.money_outcome = 'REFUNDED' THEN COALESCE(c.agreed_price_cents, 0)
                                    WHEN c.money_outcome = 'SPLIT' AND d.creator_share_percent IS NOT NULL
                                        THEN COALESCE(c.agreed_price_cents, 0) - round(
                                            COALESCE(c.agreed_price_cents, 0) * d.creator_share_percent / 100.0)
                                    ELSE 0 END AS refunded,
                               r.n AS redemptions, COALESCE(r.bills, 0) AS revenue,
                               COALESCE(r.discounts, 0) AS discount
                        FROM campaign c
                        LEFT JOIN dispute d ON d.campaign_id = c.id
                        LEFT JOIN LATERAL (
                            SELECT count(*) AS n, sum(x.bill_cents) AS bills, sum(x.discount_cents) AS discounts
                            FROM redemption x WHERE x.campaign_id = c.id
                        ) r ON TRUE
                        WHERE c.creator_id = cp.user_id AND c.status = 'COMPLETED'
                    ) k""";

    /** {@link Roi#campaignPercent} has a value: a redemption, and not everything refunded. */
    private static final String ROI_PRESENT = "pr.redemptions > 0"
            + " AND NOT (pr.refunded_cents > 0 AND pr.refunded_cents >= pr.agreed_cents)"
            + " AND (pr.agreed_cents - pr.refunded_cents + pr.discount_cents) > 0";

    /** {@link Roi#percent} in SQL, rounded half up to one decimal like it, so the filter matches what is shown. */
    private static final String ROI_PERCENT = "round((pr.revenue_cents - (pr.agreed_cents - pr.refunded_cents"
            + " + pr.discount_cents)) * 100.0 / nullif(pr.agreed_cents - pr.refunded_cents + pr.discount_cents, 0), 1)";

    private final NamedParameterJdbcTemplate jdbc;

    public CreatorSearchRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public SearchPageRows<CreatorSearchRow> search(long brandId, CreatorSearchCriteria c) {
        List<String> words = SearchText.words(c.q());
        MapSqlParameterSource params = new MapSqlParameterSource("fuzzy", FUZZY_THRESHOLD);
        StringBuilder where = new StringBuilder("""
                cp.verification_status = 'APPROVED' AND u.status = 'ACTIVE'
                """);
        List<String> scores = new ArrayList<>();

        // Every word must match at least one searchable field; the score is the sum of each word's
        // best field, with category and location weighted above name and bio.
        for (int i = 0; i < words.size(); i++) {
            String w = ":w" + i;
            String like = ":l" + i;
            params.addValue("w" + i, words.get(i));
            params.addValue("l" + i, SearchText.containsPattern(words.get(i)));
            where.append(" AND (")
                    .append(matches("cp.display_name", w, like)).append(" OR ")
                    .append(matches("cp.food_category", w, like)).append(" OR ")
                    .append(matches("cp.location", w, like)).append(" OR ")
                    .append(matches("COALESCE(cp.bio, '')", w, like)).append(")");
            scores.add("GREATEST(" + score("cp.display_name", w, like, "1.0") + ", "
                    + score("cp.food_category", w, like, "1.5") + ", "
                    + score("cp.location", w, like, "1.5") + ", "
                    + score("COALESCE(cp.bio, '')", w, like, "0.5") + ")");
        }

        addTolerantFilter(where, params, "location", "cp.location", c.location());
        addTolerantFilter(where, params, "category", "cp.food_category", c.category());
        String platform = SearchText.cleanFilter(c.platform());
        if (platform != null) {
            where.append(" AND lower(sa.platform) = lower(:platform)");
            params.addValue("platform", platform);
        }
        // sa is null for a creator without a connected account, and a comparison with null is never
        // true, so any social filter leaves such creators out (they appear when no filter is set).
        if (c.minFollowers() != null) {
            where.append(" AND sa.followers >= :minFollowers");
            params.addValue("minFollowers", c.minFollowers());
        }
        if (c.maxFollowers() != null) {
            where.append(" AND sa.followers <= :maxFollowers");
            params.addValue("maxFollowers", c.maxFollowers());
        }
        if (c.minEngagement() != null) {
            where.append(" AND sa.engagement_rate >= :minEngagement");
            params.addValue("minEngagement", c.minEngagement());
        }
        // The creator's price range must overlap the brand's range (FR-F2.5).
        if (c.minPriceCents() != null) {
            where.append(" AND cp.price_max_cents >= :minPrice");
            params.addValue("minPrice", c.minPriceCents());
        }
        if (c.maxPriceCents() != null) {
            where.append(" AND cp.price_min_cents <= :maxPrice");
            params.addValue("maxPrice", c.maxPriceCents());
        }
        // FR-F2.5: a creator with no completed campaign has no figures and is left out by either filter.
        if (c.minRedemptions() != null) {
            where.append(" AND pr.campaigns > 0 AND pr.redemptions >= :minRedemptions");
            params.addValue("minRedemptions", c.minRedemptions());
        }
        if (c.minRoi() != null) {
            where.append(" AND ").append(ROI_PRESENT).append(" AND ").append(ROI_PERCENT).append(" >= :minRoi");
            params.addValue("minRoi", c.minRoi());
        }

        String from = """
                FROM creator_profile cp
                JOIN app_user u ON u.id = cp.user_id
                LEFT JOIN LATERAL (
                    SELECT s.platform, s.followers, s.engagement_rate
                    FROM social_account s
                    WHERE s.creator_id = cp.user_id AND s.status = 'CONNECTED'
                    ORDER BY s.followers DESC NULLS LAST, s.id
                    LIMIT 1
                ) sa ON TRUE
                LEFT JOIN LATERAL (""" + PREVIOUS_RESULTS + """
                ) pr ON TRUE
                LEFT JOIN saved_creator sv ON sv.creator_id = cp.user_id AND sv.brand_id = :brandId
                WHERE\s""" + where;
        params.addValue("brandId", brandId);

        Long total = jdbc.queryForObject("SELECT count(*) " + from, params, Long.class);

        String order = scores.isEmpty()
                ? "cp.display_name, cp.user_id"
                : "(" + String.join(" + ", scores) + ") DESC, cp.display_name, cp.user_id";
        params.addValue("limit", c.size());
        params.addValue("offset", (long) c.page() * c.size());
        List<CreatorSearchRow> rows = jdbc.query("""
                SELECT cp.user_id, cp.display_name, cp.food_category, cp.location, sa.platform,
                       sa.followers, sa.engagement_rate, cp.price_min_cents, cp.price_max_cents,
                       cp.storefront_slug, (sv.creator_id IS NOT NULL) AS saved, pr.campaigns,
                       pr.redemptions, pr.revenue_cents, pr.agreed_cents, pr.refunded_cents, pr.discount_cents
                """ + from + " ORDER BY " + order + " LIMIT :limit OFFSET :offset", params,
                (rs, n) -> new CreatorSearchRow(
                        rs.getLong("user_id"),
                        rs.getString("display_name"),
                        rs.getString("food_category"),
                        rs.getString("location"),
                        rs.getString("platform"),
                        rs.getObject("followers", Long.class),
                        rs.getBigDecimal("engagement_rate"),
                        rs.getLong("price_min_cents"),
                        rs.getLong("price_max_cents"),
                        rs.getString("storefront_slug"),
                        rs.getBoolean("saved"),
                        rs.getLong("campaigns") == 0 ? null : new CreatorSearchRow.PreviousResults(
                                rs.getLong("redemptions"), rs.getLong("revenue_cents"), rs.getLong("agreed_cents"),
                                rs.getLong("refunded_cents"), rs.getLong("discount_cents"))));
        return new SearchPageRows<>(rows, total == null ? 0 : total);
    }

    /** Distinct locations and categories of approved creators, for the filter suggestions. */
    public CreatorSearchFacets facets() {
        String base = "SELECT DISTINCT %1$s FROM creator_profile cp JOIN app_user u ON u.id = cp.user_id "
                + "WHERE cp.verification_status = 'APPROVED' AND u.status = 'ACTIVE' ORDER BY %1$s";
        return new CreatorSearchFacets(
                jdbc.getJdbcTemplate().queryForList(base.formatted("cp.location"), String.class),
                jdbc.getJdbcTemplate().queryForList(base.formatted("cp.food_category"), String.class));
    }

    private static void addTolerantFilter(StringBuilder where, MapSqlParameterSource params,
                                          String name, String column, String value) {
        String clean = SearchText.cleanFilter(value);
        if (clean == null) {
            return;
        }
        where.append(" AND (").append(column).append(" ILIKE :").append(name).append("Like ESCAPE '\\' OR ")
                .append("similarity(lower(").append(column).append("), lower(:").append(name).append(")) >= 0.5)");
        params.addValue(name, clean);
        params.addValue(name + "Like", SearchText.containsPattern(clean));
    }

    // ILIKE uses the trigram GIN index; word_similarity catches typos in the remaining rows.
    private static String matches(String column, String word, String like) {
        return column + " ILIKE " + like + " ESCAPE '\\' OR word_similarity(" + word + ", " + column + ") >= :fuzzy";
    }

    private static String score(String column, String word, String like, String weight) {
        return "(CASE WHEN " + column + " ILIKE " + like + " ESCAPE '\\' THEN 1.0 ELSE word_similarity("
                + word + ", " + column + ") END) * " + weight;
    }
}
