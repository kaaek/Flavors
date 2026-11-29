package com.flavors.payment.service.impl;

import static com.flavors.payment.provider.DemoPaymentProvider.APPROVED_CARD;
import static com.flavors.payment.provider.DemoPaymentProvider.CHECKOUT_PATH;
import static com.flavors.payment.provider.DemoPaymentProvider.DECLINED_CARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.service.PaymentWindowService;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.payment.service.PaymentService;
import java.net.URI;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import com.flavors.platform.messaging.testing.InProcessBus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.whish.mode=demo", "flavors.payout.mode=simulated",
        "flavors.payout.processing-cron=-", "flavors.escrow.release-deadline-cron=-"})
@AutoConfigureMockMvc
class DemoPaymentGatewayIT {

    @Autowired PaymentService payments;
    @Autowired InProcessBus bus;
    @Autowired PaymentWindowService paymentWindows;
    @Autowired DemoPaymentProvider provider;
    @Autowired ProofReviewService reviews;
    @Autowired EscrowPayoutService payouts;
    @Autowired EscrowPaymentRepository escrows;
    @Autowired EscrowReleaseOperationRepository releases;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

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
        jdbc.update("UPDATE campaign SET payment_deadline = now() WHERE id = ?", campaign.id());
        submit(reference, APPROVED_CARD);

        assertThat(payments.reconcile(reference).orElseThrow().held()).isFalse();
        assertThat(payments.reconcile(reference).orElseThrow().status()).isEqualTo(PaymentTransactionStatus.SUCCEEDED);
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
