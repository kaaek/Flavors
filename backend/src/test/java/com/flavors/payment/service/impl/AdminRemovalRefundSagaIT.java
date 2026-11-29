package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.dto.OfferRequest;
import com.flavors.dto.StorefrontResponse.LiveOffer;
import com.flavors.enums.OfferState;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.service.OfferService;
import com.flavors.service.impl.StorefrontService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "flavors.whish.mode=demo")
class AdminRemovalRefundSagaIT {

    @Autowired
    AdminCampaignService adminCampaigns;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    InProcessBus bus;

    @Autowired
    OfferService offers;

    @Autowired
    StorefrontService storefronts;

    @Autowired
    OutboxWriter outbox;

    @Autowired
    TransactionTemplate tx;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    @Test
    void adminRemovalRefundsEscrowConfirmsCampaignOutcomeAndEndsTheLiveOffer() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        long admin = user("ADMIN");
        String storefrontSlug = "removal-" + creator;

        jdbc.update("""
                INSERT INTO brand
                    (user_id, business_name, contact_person, phone)
                VALUES (?, 'Brand', 'Contact', '1')
                """, brand);

        jdbc.update("""
                INSERT INTO creator_profile
                    (user_id, display_name, food_category,
                     location, price_min_cents, price_max_cents, verification_status, storefront_slug)
                VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0, 'APPROVED', ?)
                """, creator, storefrontSlug);

        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign
                    (brand_id, creator_id, name, status,
                     price_offered_cents, agreed_price_cents,
                     start_date, last_posting_date)
                VALUES (?, ?, 'Removal refund', 'AWAITING_PAYMENT',
                        20000, 20000, current_date, current_date)
                RETURNING id
                """, Long.class, brand, creator);

        long offer = offers.save(brand, campaign, new OfferRequest(
                20, LocalDate.now().plusDays(7), null, null, null, true, null, null, null, null)).id();
        jdbc.update("UPDATE campaign SET status = 'ACTIVE' WHERE id = ?", campaign);
        assertThat(offers.get(brand, campaign).orElseThrow().state()).isEqualTo(OfferState.LIVE);
        assertThat(storefronts.publicStorefront(storefrontSlug).offers()).extracting(LiveOffer::id)
                .containsExactly(offer);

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

        assertThat(offers.get(brand, campaign).orElseThrow().state()).isEqualTo(OfferState.ENDED);
        assertThat(storefronts.publicStorefront(storefrontSlug).offers()).isEmpty();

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

        assertRefundNotifications(campaign, brand, creator);

        // Redeliver the refund command and confirmation, then replay the fact with a fresh message ID.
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

        tx.executeWithoutResult(status -> outbox.write(PaymentEscrowRefundedV1.TYPE, PaymentEscrowRefundedV1.VERSION,
                "escrow_payment", Long.toString(escrow), null,
                new PaymentEscrowRefundedV1(campaign, escrow, 20_000L, "REMOVED_BY_ADMIN", Instant.now())));
        bus.drain();

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM audit_log
                WHERE action = 'CAMPAIGN_REFUND_CONFIRMED'
                  AND entity_type = 'campaign'
                  AND entity_id = ?
                """, Integer.class, campaign))
                .isEqualTo(1);

        assertRefundNotifications(campaign, brand, creator);
        assertThat(bus.deadLetters()).isEmpty();
        assertThat(bus.parked()).isEmpty();
    }

    private void assertRefundNotifications(long campaign, long brand, long creator) {
        assertThat(jdbc.queryForList("SELECT user_id FROM notification WHERE campaign_id = ? "
                + "AND type = 'ESCROW_REFUNDED'", Long.class, campaign)).containsExactlyInAnyOrder(brand, creator);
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
                    (email, password_hash, role, status)
                VALUES (?, 'x', ?, 'ACTIVE')
                RETURNING id
                """, Long.class,
                UUID.randomUUID() + "@example.com",
                role);
    }
}
