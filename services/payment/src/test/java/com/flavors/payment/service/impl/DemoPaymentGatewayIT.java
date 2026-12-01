package com.flavors.payment.service.impl;

import static com.flavors.payment.provider.DemoPaymentProvider.APPROVED_CARD;
import static com.flavors.payment.provider.DemoPaymentProvider.CHECKOUT_PATH;
import static com.flavors.payment.provider.DemoPaymentProvider.DECLINED_CARD;
import static com.flavors.support.CampaignReviewApiAssertions.assertIneligible;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.service.PaymentWindowService;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.payment.service.EscrowSettlementService;
import com.flavors.payment.service.PaymentService;
import com.flavors.support.LockChoreography;
import java.net.URI;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import com.flavorssaga.CampaignPaymentSaga;
import org.junit.jupiter.api.Test;
import com.flavors.platform.messaging.testing.InProcessBus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@CampaignPaymentSaga(properties = {"flavors.whish.mode=demo", "flavors.payout.mode=simulated",
        "flavors.payout.processing-cron=-", "flavors.escrow.release-deadline-cron=-",
        "flavors.payment.deadline-expiration-cron=-"})
@AutoConfigureMockMvc
class DemoPaymentGatewayIT {

    @Autowired PaymentService payments;
    @Autowired CampaignFacade campaigns;
    @Autowired PaymentMonitoring monitoring;
    @Autowired InProcessBus bus;
    @Autowired PaymentWindowService paymentWindows;
    @MockitoSpyBean DemoPaymentProvider provider;
    @Autowired ProofReviewService reviews;
    @Autowired EscrowPayoutService payouts;
    @Autowired EscrowSettlementService refunds;
    @Autowired EscrowPaymentRepository escrows;
    @Autowired EscrowReleaseOperationRepository releases;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired TransactionTemplate tx;

    @Test
    void approvalHoldsOnceAndExistingProofApprovalReleasesTheDemoPayout() throws Exception {
        CampaignFixture campaign = acceptedCampaign();
        String reference = pay(campaign, APPROVED_CARD);
        assertThat(payments.reconcile(reference).orElseThrow().held()).isTrue();
        assertThat(campaignStatus(campaign)).isEqualTo("ACTIVE");
        assertThat(auditCount(campaign, "ESCROW_HELD")).isEqualTo(1);

        jdbc.update("UPDATE campaign SET status = 'PROOF_SUBMITTED', proof_review_deadline = now() + interval '5 days' "
                + "WHERE id = ?", campaign.id());
        long submission = jdbc.queryForObject("""
                INSERT INTO proof_submission (campaign_id, round, status, submitted_at)
                VALUES (?, 1, 'SUBMITTED', now()) RETURNING id
                """, Long.class, campaign.id());
        reviews.review(campaign.brand(), campaign.id(), submission,
                new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
        bus.drain(); // payment executes campaign's AuthorizeRelease command
        var escrow = escrows.findByCampaignId(campaign.id()).orElseThrow();
        long operation = releases.findByEscrowId(escrow.getId()).orElseThrow().getId();

        assertThat(payouts.processOperation(operation)).isTrue();
        bus.drain(); // payment.payout-confirmed completes the campaign
        assertThat(escrows.findByCampaignId(campaign.id()).orElseThrow().getStatus()).isEqualTo(EscrowStatus.RELEASED);
        assertThat(campaignStatus(campaign)).isEqualTo("COMPLETED");
    }

    @Test
    void chargeAtTheDeadlineIsRefundedOnceWithoutHoldingOrActivating() throws Exception {
        CampaignFixture campaign = acceptedCampaign();
        String reference = start(campaign);
        jdbc.update("UPDATE payment_transaction SET status = 'FAILED' WHERE provider_ref = ?", reference);
        String stillOpen = start(campaign);
        makePaymentDeadlineDue(campaign);
        submit(reference, APPROVED_CARD);

        assertThat(payments.reconcile(reference).orElseThrow().held()).isFalse();
        assertThat(payments.reconcile(reference).orElseThrow().status()).isEqualTo(PaymentTransactionStatus.SUCCEEDED);
        long operation = operationOf(reference);
        assertThat(escrows.findByCampaignId(campaign.id()).orElseThrow().getStatus()).isEqualTo(EscrowStatus.PENDING);
        assertThat(refunds.processRefund(operation)).isTrue();
        assertThat(jdbc.queryForObject("SELECT refunded_cents FROM escrow_payment WHERE campaign_id = ? AND status = 'REFUNDED'",
                Long.class, campaign.id())).isEqualTo(20_003L);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_transaction t JOIN escrow_payment e ON e.id = t.escrow_id
                WHERE e.campaign_id = ? AND t.type = 'REFUND' AND t.status = 'SUCCEEDED' AND t.amount_cents = 20003
                """, Integer.class, campaign.id())).isEqualTo(1);
        assertThat(auditCount(campaign, "PAYMENT_REFUNDED")).isEqualTo(1);
        assertThat(auditCount(campaign, "ESCROW_HELD")).isZero();
        assertThat(auditCount(campaign, "CAMPAIGN_ACTIVATED")).isZero();
        paymentWindows.expireOverduePayments();
        assertThat(campaignStatus(campaign)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_transaction WHERE provider_ref = ?",
                String.class, stillOpen)).isEqualTo("PENDING");
        bus.drain();
        assertThat(jdbc.queryForObject("SELECT status FROM payment_transaction WHERE provider_ref = ?",
                String.class, stillOpen)).isEqualTo("FAILED");
        assertThat(provider.submitTestCard(stillOpen, APPROVED_CARD)).isTrue();
        assertThat(payments.reconcile(stillOpen).orElseThrow().held()).isFalse();
        assertThat(refunds.processRefund(operationOf(stillOpen))).isTrue();
        assertThat(auditCount(campaign, "PAYMENT_REFUNDED")).isEqualTo(2);
    }

    @Test
    void anAuthorizedOperationWithoutAVerifiedChargeStaysUnconfirmed() {
        CampaignFixture campaign = acceptedCampaign();
        String reference = start(campaign);
        long charge = chargeOf(reference);
        String forgottenCheckout = "demo:" + UUID.randomUUID();
        jdbc.update("UPDATE payment_transaction SET provider_ref = ? WHERE id = ?", forgottenCheckout, charge);
        assertThat(provider.hasCheckout(forgottenCheckout)).isFalse();
        long escrow = escrows.findByCampaignId(campaign.id()).orElseThrow().getId();
        long operation = jdbc.queryForObject("""
                INSERT INTO escrow_refund_operation (escrow_id, charge_transaction_id, reason, amount_cents,
                    operation_key, authorized_at, updated_at)
                VALUES (?, ?, 'NOT_HELD_RETURN', 20003, ?, now(), now()) RETURNING id
                """, Long.class, escrow, charge, "escrow-refund:" + charge);

        assertThat(refunds.processRefund(operation)).isFalse();
        assertThat(jdbc.queryForMap("SELECT status, last_error_code, payment_transaction_id "
                + "FROM escrow_refund_operation WHERE id = ?", operation))
                .containsEntry("status", "AUTHORIZED").containsEntry("last_error_code", "REFUND_CHARGE_UNVERIFIED")
                .containsEntry("payment_transaction_id", null);
        assertThat(auditCount(campaign, "PAYMENT_REFUNDED")).isZero();
    }

    @Test // T4: two refused charges, concurrent reconciliation and concurrent refund workers
    void returnsOnlyTheRefusedChargesWithoutChangingTheAcceptedEscrow() throws Exception {
        CampaignFixture campaign = acceptedCampaign();
        String accepted = start(campaign);
        jdbc.update("UPDATE payment_transaction SET status = 'FAILED' WHERE provider_ref = ?", accepted);
        String refused = start(campaign);
        jdbc.update("UPDATE payment_transaction SET status = 'FAILED' WHERE provider_ref = ?", refused);
        String alsoRefused = start(campaign);
        for (String reference : new String[] {accepted, refused, alsoRefused}) {
            assertThat(provider.submitTestCard(reference, APPROVED_CARD)).isTrue();
        }
        assertThat(campaigns.activate(campaign.id(), chargeOf(accepted), 20_003).accepted()).isTrue();
        long escrow = escrows.findByCampaignId(campaign.id()).orElseThrow().getId();

        try (LockChoreography race = new LockChoreography(jdbc, tx, "escrow_payment", escrow)) {
            var callback = race.queue(() -> payments.reconcile(refused));
            var replay = race.queue(() -> payments.reconcile(refused));
            var overlappingCharge = race.queue(() -> payments.reconcile(alsoRefused));
            race.open();
            for (var result : List.of(callback, replay, overlappingCharge)) {
                assertThat(result.get(30, TimeUnit.SECONDS).orElseThrow().held()).isFalse();
            }
        }

        long operation = operationOf(refused);
        try (LockChoreography race = new LockChoreography(jdbc, tx, "escrow_payment", escrow)) {
            var first = race.queue(() -> refunds.processRefund(operation));
            var second = race.queue(() -> refunds.processRefund(operation));
            race.open();
            assertThat(first.get(30, TimeUnit.SECONDS)).isTrue();
            assertThat(second.get(30, TimeUnit.SECONDS)).isFalse();
        }
        verify(provider).refundOperation("escrow-refund:" + chargeOf(refused), refused, 20_003, 20_003, "USD");
        assertThat(escrows.findById(escrow).orElseThrow().getStatus()).isEqualTo(EscrowStatus.PENDING);
        assertThat(payments.reconcile(accepted).orElseThrow().held()).isTrue();
        assertThat(payments.reconcile(refused).orElseThrow().held()).isFalse();
        assertThat(refunds.processRefund(operationOf(alsoRefused))).isTrue();
        assertThat(jdbc.queryForList("""
                SELECT charge_transaction_id FROM escrow_refund_operation
                WHERE escrow_id = ? AND reason = 'NOT_HELD_RETURN' AND status = 'CONFIRMED'
                """, Long.class, escrow)).containsExactlyInAnyOrder(chargeOf(refused), chargeOf(alsoRefused));
        assertThat(jdbc.queryForMap("SELECT status, refunded_cents FROM escrow_payment WHERE id = ?", escrow))
                .containsEntry("status", "HELD").containsEntry("refunded_cents", 0L);
        assertThat(jdbc.queryForMap("SELECT status, money_outcome, activated_charge_txn_id FROM campaign WHERE id = ?",
                campaign.id())).containsEntry("status", "ACTIVE").containsEntry("money_outcome", null)
                .containsEntry("activated_charge_txn_id", chargeOf(accepted));
        assertThat(auditCount(campaign, "PAYMENT_REFUNDED")).isEqualTo(2);
        var payment = monitoring.snapshots(List.of(campaign.id())).get(campaign.id());
        assertThat(payment.refunds().authorizedCount()).isZero();
        assertThat(payment.refunds().confirmedCount()).isEqualTo(2);
        assertThat(payment.refundedCents()).isEqualTo(40_006);
        assertIneligible(mvc, campaign.brand(), campaign.id());
    }

    @Test
    void aFailureAfterProviderSuccessRollsBackAndRecoversTheSameDemoReceipt() {
        CampaignFixture campaign = acceptedCampaign();
        String reference = start(campaign);
        makePaymentDeadlineDue(campaign);
        assertThat(provider.submitTestCard(reference, APPROVED_CARD)).isTrue();
        payments.reconcile(reference);
        long operation = operationOf(reference);
        String key = "escrow-refund:" + chargeOf(reference);

        doThrow(new IllegalStateException("demo temporarily unavailable")).doCallRealMethod().when(provider)
                .refundOperation(key, reference, 20_003, 20_003, "USD");
        assertThat(refunds.processRefund(operation)).isFalse();
        assertThat(refunds.processRefund(operation)).isFalse(); // backoff, no second provider call yet
        assertThat(jdbc.queryForMap("SELECT status, attempts, last_error_code FROM escrow_refund_operation WHERE id = ?",
                operation)).containsEntry("status", "AUTHORIZED").containsEntry("attempts", 1)
                .containsEntry("last_error_code", "PROVIDER_REFUND_FAILED");
        verify(provider).refundOperation(key, reference, 20_003, 20_003, "USD");
        jdbc.update("UPDATE escrow_refund_operation SET next_attempt_at = now() - interval '1 second' WHERE id = ?", operation);

        // The demo succeeds, then the ledger insert fails, rolling back confirmation and all downstream writes.
        String constraint = "fail_refund_" + operation;
        jdbc.execute("ALTER TABLE payment_transaction ADD CONSTRAINT " + constraint
                + " CHECK (idempotency_key IS DISTINCT FROM '" + key + "') NOT VALID");
        try {
            assertThatThrownBy(() -> refunds.processRefund(operation))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            verify(provider, times(2)).refundOperation(key, reference, 20_003, 20_003, "USD");
            assertThat(jdbc.queryForMap("SELECT status, provider_ref, payment_transaction_id "
                    + "FROM escrow_refund_operation WHERE id = ?", operation)).containsEntry("status", "AUTHORIZED")
                    .containsEntry("provider_ref", null).containsEntry("payment_transaction_id", null);
            assertThat(auditCount(campaign, "PAYMENT_REFUNDED")).isZero();
        } finally {
            jdbc.execute("ALTER TABLE payment_transaction DROP CONSTRAINT " + constraint);
        }

        assertThat(refunds.processRefund(operation)).isTrue();
        assertThat(refunds.processRefund(operation)).isFalse();
        assertThat(jdbc.queryForMap("SELECT r.status, r.provider_ref, t.idempotency_key FROM escrow_refund_operation r "
                + "JOIN payment_transaction t ON t.id = r.payment_transaction_id WHERE r.id = ?", operation))
                .containsEntry("status", "CONFIRMED").containsEntry("provider_ref", "demo-refund:" + key)
                .containsEntry("idempotency_key", key);
        assertThat(auditCount(campaign, "PAYMENT_REFUNDED")).isEqualTo(1);
    }

    private long operationOf(String reference) {
        return jdbc.queryForObject("SELECT id FROM escrow_refund_operation WHERE charge_transaction_id = ?",
                Long.class, chargeOf(reference));
    }

    private long chargeOf(String reference) {
        return jdbc.queryForObject("SELECT id FROM payment_transaction WHERE provider_ref = ?", Long.class, reference);
    }

    @Test // EEC-108: a refund that keeps failing is flagged after 10 attempts, alerted once a day, and still retried
    void aRefundThatKeepsFailingIsFlaggedAfterTenAttemptsAndStillConfirmsLater() {
        CampaignFixture campaign = acceptedCampaign();
        String reference = start(campaign);
        makePaymentDeadlineDue(campaign);
        assertThat(provider.submitTestCard(reference, APPROVED_CARD)).isTrue();
        payments.reconcile(reference);
        long operation = operationOf(reference);
        String key = "escrow-refund:" + chargeOf(reference);
        doThrow(new IllegalStateException("demo temporarily unavailable")).when(provider)
                .refundOperation(key, reference, 20_003, 20_003, "USD");

        java.sql.Timestamp firstAlert = null;
        for (int attempt = 1; attempt <= 11; attempt++) {
            assertThat(refunds.processRefund(operation)).isFalse();
            var row = jdbc.queryForMap("SELECT attempts, stuck_alerted_at FROM escrow_refund_operation WHERE id = ?",
                    operation);
            assertThat(row).containsEntry("attempts", attempt);
            assertThat(row.get("stuck_alerted_at") != null).as("alerted after attempt %d", attempt)
                    .isEqualTo(attempt >= 10);
            if (attempt == 10) {
                firstAlert = (java.sql.Timestamp) row.get("stuck_alerted_at");
            } else if (attempt == 11) {
                assertThat(row.get("stuck_alerted_at")).as("not repeated within a day").isEqualTo(firstAlert);
            }
            var pending = monitoring.snapshots(List.of(campaign.id())).get(campaign.id()).refunds();
            assertThat(pending.needsAttention()).isEqualTo(attempt >= 10);
            assertThat(pending.attempts()).isEqualTo(attempt);
            assertThat(pending.lastErrorCode()).isEqualTo("PROVIDER_REFUND_FAILED");
            jdbc.update("UPDATE escrow_refund_operation SET next_attempt_at = now() - interval '1 second' WHERE id = ?",
                    operation);
        }

        org.mockito.Mockito.doCallRealMethod().when(provider).refundOperation(key, reference, 20_003, 20_003, "USD");
        assertThat(refunds.processRefund(operation)).isTrue();
        var settled = monitoring.snapshots(List.of(campaign.id())).get(campaign.id()).refunds();
        assertThat(settled.needsAttention()).isFalse();
        assertThat(settled.attempts()).isNull();
        assertThat(settled.confirmedCount()).isEqualTo(1);
    }

    @Test
    void declinedCardFailsAndCannotBeChangedToApprovedOnTheSameAttempt() throws Exception {
        CampaignFixture campaign = acceptedCampaign();
        String reference = pay(campaign, DECLINED_CARD);
        assertThat(payments.reconcile(reference).orElseThrow().status()).isEqualTo(PaymentTransactionStatus.FAILED);
        assertThat(provider.submitTestCard(reference, APPROVED_CARD)).isTrue();
        assertThat(payments.reconcile(reference).orElseThrow().status()).isEqualTo(PaymentTransactionStatus.FAILED);
        assertThat(campaignStatus(campaign)).isEqualTo("AWAITING_PAYMENT");
        assertThat(escrows.findByCampaignId(campaign.id()).orElseThrow().getStatus()).isEqualTo(EscrowStatus.PENDING);
        assertThat(auditCount(campaign, "PAYMENT_FAILED")).isEqualTo(1);
    }

    private void makePaymentDeadlineDue(CampaignFixture campaign) {
        // Use the JVM clock that decides activation, even when PostgreSQL's clock differs.
        var deadline = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        jdbc.update("UPDATE campaign SET payment_deadline = ? WHERE id = ?", deadline, campaign.id());
    }

    private String start(CampaignFixture campaign) {
        URI checkout = URI.create(payments.startPayment(campaign.brand(), campaign.id(), UUID.randomUUID().toString())
                .checkoutUrl());
        assertThat(checkout.getPath()).isEqualTo(CHECKOUT_PATH);
        return checkout.getQuery().substring("externalId=".length());
    }

    private String pay(CampaignFixture campaign, String card) throws Exception {
        String reference = start(campaign);
        submit(reference, card);
        return reference;
    }

    private void submit(String reference, String card) throws Exception {
        var page = mvc.perform(get(CHECKOUT_PATH).param("externalId", reference)).andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(page.getContentAsString()).contains(APPROVED_CARD, DECLINED_CARD);
        var csrf = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(page.getContentAsString());
        assertThat(csrf.find()).isTrue();
        var cookie = page.getCookie("XSRF-TOKEN");
        assertThat(cookie).isNotNull();
        var result = mvc.perform(post(CHECKOUT_PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("externalId", reference).param("card", card).param("_csrf", csrf.group(1)).cookie(cookie))
                .andExpect(status().isSeeOther()).andReturn().getResponse();
        mvc.perform(get(URI.create(result.getRedirectedUrl()))).andExpect(status().isFound());
    }

    private CampaignFixture acceptedCampaign() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Brand', 'K', '1')", brand);
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, price_max_cents)
                VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0)
                """, creator);
        long id = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Demo', 'AWAITING_PAYMENT', 20003, 20003, current_date + 1, current_date + 10,
                        now() - interval '2 days', now() - interval '1 day', now() + interval '2 days')
                RETURNING id
                """, Long.class, brand, creator);
        return new CampaignFixture(brand, id);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private String campaignStatus(CampaignFixture campaign) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, campaign.id());
    }

    private long auditCount(CampaignFixture campaign, String action) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_type = 'campaign' AND entity_id = ? AND action = ?",
                Long.class, campaign.id(), action);
    }

    private record CampaignFixture(long brand, long id) {}
}
