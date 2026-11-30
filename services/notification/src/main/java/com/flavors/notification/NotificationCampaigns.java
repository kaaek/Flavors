package com.flavors.notification;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The notification service's own copy of each campaign (V21), fed by campaign.status-changed, so payment events can be
 * turned into notifications without asking campaign (EEC-107). Every method runs inside the consumer's inbox
 * transaction.
 */
@Repository
class NotificationCampaigns {

    record Campaign(long campaignId, long brandId, Long creatorId, String name) {
    }

    private final JdbcTemplate jdbc;

    NotificationCampaigns(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Insert or update the copy. An older or repeated transition cannot overwrite a newer one. */
    void apply(long campaignId, long brandId, Long creatorId, String name, long campaignVersion) {
        jdbc.update("""
                INSERT INTO notification_campaign (campaign_id, brand_id, creator_id, name, campaign_version)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (campaign_id) DO UPDATE SET
                    brand_id = EXCLUDED.brand_id, creator_id = EXCLUDED.creator_id, name = EXCLUDED.name,
                    campaign_version = EXCLUDED.campaign_version
                WHERE notification_campaign.campaign_version < EXCLUDED.campaign_version
                """, campaignId, brandId, creatorId, name, campaignVersion);
    }

    Optional<Campaign> find(long campaignId) {
        return jdbc.query("""
                SELECT campaign_id, brand_id, creator_id, name FROM notification_campaign WHERE campaign_id = ?
                """, (rs, row) -> new Campaign(rs.getLong("campaign_id"), rs.getLong("brand_id"),
                        rs.getObject("creator_id", Long.class), rs.getString("name")), campaignId)
                .stream().findFirst();
    }

    /**
     * Claims the "payment held" notifications of this escrow. True the first time only, whatever repairs and
     * redeliveries follow; a concurrent second claim waits for the first to commit and then gets false.
     *
     * <p>Also false when a payment from before EEC-107 already wrote them, which it still does while it runs during a
     * rollout (escrows held before V21 are claimed by V21 itself). That payment wrote them in the transaction that
     * recorded the event, so they are visible before the event can arrive; a campaign has one escrow, so the campaign's
     * ESCROW_HELD notifications are this escrow's.
     */
    boolean claimHeldNotifications(long escrowId, long campaignId) {
        boolean first = jdbc.update("""
                INSERT INTO notification_escrow_held (escrow_id, campaign_id) VALUES (?, ?)
                ON CONFLICT (escrow_id) DO NOTHING
                """, escrowId, campaignId) == 1;
        return first && Boolean.FALSE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM notification WHERE campaign_id = ? AND type = 'ESCROW_HELD')
                """, Boolean.class, campaignId));
    }
}
