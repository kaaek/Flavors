package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.flavors.support.CampaignReviewApiAssertions.assertIneligible;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.dto.EscrowResponse.MoneyOutcome;
import com.flavors.payment.service.CreatorPaymentReadService;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.platform.web.CorrelationContext;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.whish.mode=demo", "flavors.payout.processing-cron=-"})
@AutoConfigureMockMvc
class AdminRemovalRefundSagaIT {

    @Autowired
    AdminCampaignService adminCampaigns;

    @Autowired
    CreatorPaymentReadService creatorPayments;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    com.flavors.payment.service.EscrowSettlementService refundExecutor;

    @Autowired
    InProcessBus bus;

    @Autowired
    OutboxWriter outbox;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    MockMvc mvc;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    @Test
    void adminRemovalRefundsEscrowAndConfirmsCampaignOutcome() throws Exception {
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
                     location, price_min_cents, price_max_cents, verification_status)
                VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0, 'APPROVED')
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
                    (campaign_id, creator_id, amount_cents, provider,
                     status, held_at)
                VALUES (?, ?, 20000, 'DEMO', 'HELD', now())
                RETURNING id
                """, Long.class, campaign, creator);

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

        assertThatThrownBy(() -> adminCampaigns.remove(campaign, admin, " "))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(eventCount(campaign, CampaignStatusChangedV1.TYPE)).isZero();

        // Admin removal commits a lifecycle event and the refund command.
        CorrelationContext.set("eec108-removal");
        try {
            adminCampaigns.remove(campaign, admin, "Rules violation");
        } finally {
            CorrelationContext.clear();
        }

        assertThat(campaignStatus(campaign))
                .isEqualTo("REMOVED");
        assertThat(jdbc.queryForMap("""
                SELECT details->>'adminId' AS admin_id, details->>'reason' AS reason,
                       details->>'previousStatus' AS previous_status
                FROM audit_log
                WHERE action = 'CAMPAIGN_REMOVED' AND entity_type = 'campaign' AND entity_id = ?
                """, campaign))
                .containsEntry("admin_id", Long.toString(admin))
                .containsEntry("reason", "Rules violation")
                .containsEntry("previous_status", "ACTIVE");

        assertThat(escrowStatus(escrow))
                .isEqualTo("HELD");
        var pending = creatorPayments.get(creator, campaign);
        assertThat(pending.campaignStatus()).isEqualTo(CampaignStatus.REMOVED);
        assertThat(pending.escrow().status()).isEqualTo(EscrowStatus.HELD);
        assertThat(pending.escrow().moneyOutcome()).isNull();
        assertThat(pending.escrow().refundedCents()).isZero();
        assertIneligible(mvc, brand, campaign);

        assertThat(eventCount(
                campaign, RefundEscrowV1.TYPE))
                .isEqualTo(1);
        assertThat(jdbc.queryForMap("""
                SELECT o.version, o.state_version, c.state_version AS campaign_version,
                       (o.payload->>'campaignVersion')::bigint AS payload_version,
                       (o.payload->>'changedAt')::timestamptz = c.updated_at AS matching_timestamp,
                       o.payload->>'brandId' AS brand_id, o.payload->>'creatorId' AS creator_id,
                       o.payload->>'name' AS name, o.payload->>'fromStatus' AS from_status,
                       o.payload->>'toStatus' AS to_status
                FROM outbox o JOIN campaign c ON o.aggregate_id = c.id::text
                WHERE o.type = ? AND c.id = ? AND o.payload->>'campaignId' = c.id::text
                """, CampaignStatusChangedV1.TYPE, campaign))
                .containsEntry("version", CampaignStatusChangedV1.VERSION)
                .containsEntry("state_version", 1L).containsEntry("campaign_version", 1L)
                .containsEntry("payload_version", 1L).containsEntry("matching_timestamp", true)
                .containsEntry("brand_id", Long.toString(brand)).containsEntry("creator_id", Long.toString(creator))
                .containsEntry("name", "Removal refund").containsEntry("from_status", "ACTIVE")
                .containsEntry("to_status", "REMOVED");

        assertThatThrownBy(() -> adminCampaigns.remove(campaign, admin, "Repeated removal"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(eventCount(campaign, CampaignStatusChangedV1.TYPE)).isEqualTo(1);
        assertThat(eventCount(campaign, RefundEscrowV1.TYPE)).isEqualTo(1);

        bus.drain();
        long operation = jdbc.queryForObject("SELECT id FROM escrow_refund_operation WHERE charge_transaction_id = ?",
                Long.class, charge);
        assertThat(jdbc.queryForMap("SELECT status, reason, amount_cents, correlation_id FROM escrow_refund_operation WHERE id = ?",
                operation)).containsEntry("status", "AUTHORIZED").containsEntry("reason", "REMOVED_BY_ADMIN")
                .containsEntry("amount_cents", 20_000L).containsEntry("correlation_id", "eec108-removal");
        assertThat(creatorPayments.get(creator, campaign).escrow().refundStatus()).isEqualTo("AUTHORIZED");
        assertThat(escrowStatus(escrow)).isEqualTo("HELD");
        assertThat(refundCount(escrow)).isZero();
        assertThat(eventCount(campaign, PaymentEscrowRefundedV1.TYPE)).isZero();
        assertThat(refundExecutor.processRefund(operation)).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM escrow_refund_operation WHERE id = ?", String.class,
                operation)).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT money_outcome FROM campaign WHERE id = ?", String.class, campaign))
                .isNull();
        bus.drain();

        assertThat(escrowStatus(escrow))
                .isEqualTo("REFUNDED");
        var confirmed = creatorPayments.list(creator, 0, 20).content().getFirst();
        assertThat(confirmed.campaignId()).isEqualTo(campaign);
        assertThat(confirmed.campaignStatus()).isEqualTo(CampaignStatus.REMOVED);
        assertThat(confirmed.escrow().status()).isEqualTo(EscrowStatus.REFUNDED);
        assertThat(confirmed.escrow().moneyOutcome()).isEqualTo(MoneyOutcome.REFUNDED);
        assertThat(confirmed.escrow().refundedCents()).isEqualTo(20_000);
        assertThat(confirmed.escrow().creatorNetCents()).isNull();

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
        assertIneligible(mvc, brand, campaign);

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
        assertThat(jdbc.queryForObject("SELECT correlation_id FROM outbox WHERE type = ? AND aggregate_id = ?",
                String.class, PaymentEscrowRefundedV1.TYPE, Long.toString(escrow))).isEqualTo("eec108-removal");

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
