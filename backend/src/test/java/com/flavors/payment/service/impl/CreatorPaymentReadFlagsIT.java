package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.payment.dto.CreatorPaymentResponse;
import com.flavors.payment.service.CreatorPaymentReadService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The campaign-side flags of the creator-payments read ({@code cancellationRefundRequested}, {@code disputeDecided}),
 * straight from the repository query against a real database: the rows are inserted directly, so only the read is under test.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "flavors.whish.mode=demo")
class CreatorPaymentReadFlagsIT {

    @Autowired CreatorPaymentReadService creatorPayments;
    @Autowired JdbcTemplate jdbc;

    @Test
    void aCancelledCampaignWithAFullRefundRaisesOnlyTheRefundFlag() {
        long creator = creator();
        long campaign = campaign(creator, "CANCELLED");
        cancellation(campaign, "BEFORE_WORK", "FULL_REFUND");

        assertFlags(creatorPayments.get(creator, campaign), true, false);
    }

    @Test
    void aCancellationWithoutARefundDoesNotRaiseTheRefundFlag() {
        long creator = creator();
        long campaign = campaign(creator, "CANCELLED");
        cancellation(campaign, "BEFORE_ACCEPTANCE", "NO_CHARGE");

        assertFlags(creatorPayments.get(creator, campaign), false, false);
    }

    @Test
    void aDecidedDisputeRaisesOnlyTheDecidedFlagAndAnOpenOneRaisesNone() {
        long creator = creator();
        long decided = campaign(creator, "DISPUTED");
        dispute(decided, "DECIDED");
        long open = campaign(creator, "DISPUTED");
        dispute(open, "OPEN");

        assertFlags(creatorPayments.get(creator, decided), false, true);
        assertFlags(creatorPayments.get(creator, open), false, false);
    }

    @Test
    void theListCarriesTheSameFlagsPerCampaign() {
        long creator = creator();
        long refunded = campaign(creator, "CANCELLED");
        cancellation(refunded, "BEFORE_WORK", "FULL_REFUND");
        long decided = campaign(creator, "DISPUTED");
        dispute(decided, "DECIDED");
        long plain = campaign(creator, "ACTIVE");

        var rows = creatorPayments.list(creator, 0, 10).content();

        assertThat(rows).extracting(CreatorPaymentResponse::campaignId).containsExactly(plain, decided, refunded);
        assertFlags(rows.get(0), false, false);
        assertFlags(rows.get(1), false, true);
        assertFlags(rows.get(2), true, false);
    }

    private static void assertFlags(CreatorPaymentResponse payment, boolean refundRequested, boolean disputeDecided) {
        assertThat(payment.cancellationRefundRequested()).isEqualTo(refundRequested);
        assertThat(payment.disputeDecided()).isEqualTo(disputeDecided);
    }

    private long campaign(long creator, String status) {
        long brand = user("BRAND");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'K', '1')",
                brand);
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at)
                VALUES (?, ?, 'Flags', ?, 20000, 20000, current_date - 3, current_date + 7,
                        now() - interval '6 days', now() - interval '5 days') RETURNING id
                """, Long.class, brand, creator, status);
    }

    private void cancellation(long campaign, String stage, String outcome) {
        jdbc.update("INSERT INTO cancellation (campaign_id, cancelled_by, stage, outcome) "
                + "SELECT id, brand_id, ?, ? FROM campaign WHERE id = ?", stage, outcome, campaign);
    }

    private void dispute(long campaign, String status) {
        boolean decided = status.equals("DECIDED");
        long admin = decided ? user("ADMIN") : 0;
        jdbc.update("""
                INSERT INTO dispute (campaign_id, origin, evidence_deadline, status, creator_share_percent, decided_by,
                                     decided_at)
                VALUES (?, 'REJECTION', now() + interval '3 days', ?, ?, ?, CASE WHEN ? THEN now() END)
                """, campaign, status, decided ? 60 : null, decided ? admin : null, decided);
    }

    private long creator() {
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Lara', 'Burgers', 'Beirut', 0, 0)", creator);
        return creator;
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }
}
