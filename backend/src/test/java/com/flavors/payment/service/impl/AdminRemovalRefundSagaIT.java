package com.flavors.payment.service.impl;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.platform.messaging.testing.InProcessBus;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "flavors.whish.mode=demo")
class AdminRemovalRefundSagaIT {

    @Autowired
    AdminCampaignService adminCampaigns;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    InProcessBus bus;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    @Test
    void adminRemovalRefundsEscrowAndConfirmsCampaignOutcome() {

        long brand = user("BRAND");
        long creator = user("CREATOR");
        long admin = user("ADMIN");

        jdbc.update("""
                INSERT INTO brand
                    (user_id, business_name, contact_person, phone)
                VALUES (?, 'Brand', 'Contact', '1')
                """, brand);

        jdbc.update("""
                INSERT INTO creator_profile
                    (user_id, display_name, food_category,
                     location, price_min_cents, price_max_cents)
                VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0)
                """, creator);

        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign
                    (brand_id, creator_id, name, status,
                     price_offered_cents, agreed_price_cents,
                     start_date, last_posting_date)
                VALUES (?, ?, 'Removal refund', 'ACTIVE',
                        20000, 20000, current_date, current_date)
                RETURNING id
                """, Long.class, brand, creator);

        long escrow = jdbc.queryForObject("""
                INSERT INTO escrow_payment
                    (campaign_id, amount_cents, provider,
                     status, held_at)
                VALUES (?, 20000, 'DEMO', 'HELD', now())
                RETURNING id
                """, Long.class, campaign);

        long charge = jdbc.queryForObject("""
                INSERT INTO payment_transaction
                    (escrow_id, type, status, amount_cents,
                     provider_ref, activation_outcome)
                VALUES (?, 'CHARGE', 'SUCCEEDED', 20000,
                        ?, 'ACTIVATED')
                RETURNING id
                """, Long.class, escrow,
                "demo-charge-" + UUID.randomUUID());

        jdbc.update("""
                UPDATE campaign
                SET activated_charge_txn_id = ?
                WHERE id = ?
                """, charge, campaign);

        // Admin removal writes the refund command.
        adminCampaigns.remove(
                campaign,
                admin,
                "Rules violation");

        assertThat(campaignStatus(campaign))
                .isEqualTo("REMOVED");

        assertThat(escrowStatus(escrow))
                .isEqualTo("HELD");

        assertThat(eventCount(
                campaign, RefundEscrowV1.TYPE))
                .isEqualTo(1);

        // Deliver the command to payment and its
        // confirmation event back to campaign.
        bus.drain();

        assertThat(escrowStatus(escrow))
                .isEqualTo("REFUNDED");

        assertThat(jdbc.queryForObject("""
                SELECT refunded_cents
                FROM escrow_payment
                WHERE id = ?
                """, Long.class, escrow))
                .isEqualTo(20000L);

        assertThat(jdbc.queryForObject("""
                SELECT money_outcome
                FROM campaign
                WHERE id = ?
                """, String.class, campaign))
                .isEqualTo("REFUNDED");

        assertThat(campaignStatus(campaign))
                .isEqualTo("REMOVED");

        assertThat(refundCount(escrow))
                .isEqualTo(1);

        assertThat(jdbc.queryForObject("""
                SELECT idempotency_key
                FROM payment_transaction
                WHERE escrow_id = ?
                  AND type = 'REFUND'
                """, String.class, escrow))
                .isEqualTo("escrow-refund:" + charge);

        assertThat(eventCount(
                campaign, PaymentEscrowRefundedV1.TYPE))
                .isEqualTo(1);

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM audit_log
                WHERE action = 'CAMPAIGN_REFUND_CONFIRMED'
                  AND entity_type = 'campaign'
                  AND entity_id = ?
                """, Integer.class, campaign))
                .isEqualTo(1);

        // Redeliver the refund command and confirmation.
        bus.redeliver(messageId(
                campaign, RefundEscrowV1.TYPE));

        bus.redeliver(messageId(
                campaign, PaymentEscrowRefundedV1.TYPE));

        bus.drain();

        // Neither refund nor confirmation is duplicated.
        assertThat(refundCount(escrow))
                .isEqualTo(1);

        assertThat(eventCount(
                campaign, PaymentEscrowRefundedV1.TYPE))
                .isEqualTo(1);

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM audit_log
                WHERE action = 'CAMPAIGN_REFUND_CONFIRMED'
                  AND entity_type = 'campaign'
                  AND entity_id = ?
                """, Integer.class, campaign))
                .isEqualTo(1);

        assertThat(bus.deadLetters()).isEmpty();
    }

    private String campaignStatus(long campaign) {
        return jdbc.queryForObject(
                "SELECT status FROM campaign WHERE id = ?",
                String.class, campaign);
    }

    private String escrowStatus(long escrow) {
        return jdbc.queryForObject(
                "SELECT status FROM escrow_payment WHERE id = ?",
                String.class, escrow);
    }

    private int refundCount(long escrow) {
        return jdbc.queryForObject("""
                SELECT count(*)
                FROM payment_transaction
                WHERE escrow_id = ?
                  AND type = 'REFUND'
                  AND status = 'SUCCEEDED'
                """, Integer.class, escrow);
    }

    private int eventCount(long campaign, String type) {
        return jdbc.queryForObject("""
                SELECT count(*)
                FROM outbox
                WHERE type = ?
                  AND payload->>'campaignId' = ?
                """, Integer.class,
                type, Long.toString(campaign));
    }

    private String messageId(long campaign, String type) {
        return jdbc.queryForObject("""
                SELECT message_id::text
                FROM outbox
                WHERE type = ?
                  AND payload->>'campaignId' = ?
                """, String.class,
                type, Long.toString(campaign));
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user
                    (email, password_hash, role)
                VALUES (?, 'x', ?)
                RETURNING id
                """, Long.class,
                UUID.randomUUID() + "@example.com",
                role);
    }
}