package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.entity.Notification;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "flavors.payment.deadline-expiration-cron=-")
class CampaignEscrowConsistencyIT {
    @Autowired CampaignEscrowConsistencyJob job;
    @Autowired JdbcTemplate jdbc;

    @Test
    void reportsImpossibleStatesAndLeavesFinancialRowsAlone() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        long admin = user("ADMIN");
        jdbc.update("insert into brand (user_id, business_name, contact_person, phone) values (?, 'Brand', 'K', '1')", brand);
        jdbc.update("""
                insert into creator_profile (user_id, display_name, food_category, location, price_min_cents, price_max_cents)
                values (?, 'Creator', 'Food', 'Beirut', 0, 0)
                """, creator);

        long expiredWithHold = campaign(brand, creator, "EXPIRED", null, "HELD");
        long completedWithoutEscrow = campaign(brand, creator, "COMPLETED", "RELEASED", null);
        long incompleteSplit = campaign(brand, creator, "COMPLETED", "SPLIT", "RELEASED");
        long completed = campaign(brand, creator, "COMPLETED", "RELEASED", "RELEASED");
        long refunded = campaign(brand, creator, "CANCELLED", "REFUNDED", "REFUNDED");
        long split = campaign(brand, creator, "COMPLETED", "SPLIT", "RELEASED");
        long dispute = jdbc.queryForObject("""
                insert into dispute (campaign_id, origin, evidence_deadline, status, creator_share_percent,
                    decided_by, decided_at, settled_at)
                values (?, 'REJECTION', now(), 'DECIDED', 60, ?, now(), now()) returning id
                """, Long.class, split, admin);
        jdbc.update("""
                insert into escrow_dispute_settlement (escrow_id, dispute_id, creator_share_percent, share_cents,
                    fee_cents, creator_net_cents, refunded_cents, decided_at, settled_at)
                select id, ?, 60, 12000, 1800, 10200, 8000, now(), now() from escrow_payment where campaign_id = ?
                """, dispute, split);
        long expired = campaign(brand, creator, "EXPIRED", null, null);
        long lateCharge = campaign(brand, creator, "EXPIRED", null, "PENDING");
        long lateRefund = campaign(brand, creator, "EXPIRED", null, "REFUNDED");
        long activating = campaign(brand, creator, "ACTIVE", null, "PENDING");
        long freezing = campaign(brand, creator, "DISPUTED", null, "HELD");
        long completing = campaign(brand, creator, "PROOF_SUBMITTED", null, "RELEASED");
        long refunding = campaign(brand, creator, "REMOVED", null, "HELD");
        long confirmingRefund = campaign(brand, creator, "CANCELLED", null, "REFUNDED");

        job.checkCampaignEscrows();

        assertThat(jdbc.queryForList("select campaign_id from notification where user_id = ? and type = ?",
                Long.class, admin, Notification.CAMPAIGN_ESCROW_INCONSISTENCY))
                .containsExactlyInAnyOrder(expiredWithHold, completedWithoutEscrow, incompleteSplit);
        for (long id : new long[] {expiredWithHold, completedWithoutEscrow, incompleteSplit}) {
            assertThat(audits(id)).isEqualTo(1);
        }
        for (long id : new long[] {completed, refunded, split, expired, lateCharge, lateRefund, activating, freezing,
                completing, refunding, confirmingRefund}) {
            assertThat(audits(id)).isZero();
        }
        assertThat(jdbc.queryForObject("select status from campaign where id = ?", String.class, expiredWithHold))
                .isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("select status from escrow_payment where campaign_id = ?", String.class, expiredWithHold))
                .isEqualTo("HELD");
        assertThat(jdbc.queryForObject("select count(*) from escrow_payment where campaign_id = ?", Integer.class,
                completedWithoutEscrow)).isZero();
    }

    private int audits(long campaignId) {
        return jdbc.queryForObject("select count(*) from audit_log where action = ? and entity_id = ?", Integer.class,
                Notification.CAMPAIGN_ESCROW_INCONSISTENCY, campaignId);
    }

    private long user(String role) {
        return jdbc.queryForObject("insert into app_user (email, password_hash, role) values (?, 'x', ?) returning id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private long campaign(long brand, long creator, String status, String outcome, String escrowStatus) {
        long id = jdbc.queryForObject("""
                insert into campaign (brand_id, creator_id, name, status, money_outcome,
                    price_offered_cents, agreed_price_cents, start_date, last_posting_date, removed_reason)
                values (?, ?, 'Consistency check', ?, ?, 20000, 20000, current_date, current_date, ?) returning id
                """, Long.class, brand, creator, status, outcome, status.equals("REMOVED") ? "Test removal" : null);
        if (escrowStatus != null) {
            jdbc.update("""
                    insert into escrow_payment (campaign_id, creator_id, amount_cents, provider, status)
                    values (?, ?, 20000, 'test-only', ?)
                    """, id, creator, escrowStatus);
        }
        return id;
    }
}
