package com.flavors.payment.staging;

import static com.flavors.payment.provider.DemoPaymentProvider.APPROVED_CARD;
import static com.flavors.payment.provider.DemoPaymentProvider.CHECKOUT_PATH;
import static com.flavors.payment.provider.DemoPaymentProvider.DECLINED_CARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.campaign.api.ActivationResult;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignPayability;
import com.flavors.campaign.api.CampaignPaymentState;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.exception.CampaignResponseStateException;
import com.flavors.payment.controller.DemoCheckoutController;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.service.PaymentService;
import com.flavors.payment.service.impl.EscrowRefundJob;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Imports the demo checkout in a disposable test context only. */
@SpringBootTest(properties = {"flavors.whish.mode=demo", "flavors.payout.processing-cron=-"})
@AutoConfigureMockMvc
@Import({PaymentStagingIT.Database.class, DemoCheckoutController.class})
class PaymentDemoIT {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PaymentService payments;
    @Autowired EscrowRefundJob refundJob;
    @MockitoBean CampaignFacade campaigns;

    @Test
    void retriesCannotOpenPaymentOrEscrowUntilTheCreatorConfirms() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        long campaign = payableCampaign(brand, creator);
        when(campaigns.payability(eq(brand), eq(campaign), any(Instant.class))).thenReturn(
                new CampaignPayability(false, CampaignStatus.AWAITING_CREATOR_RECONFIRMATION,
                        20003L, null, brand, creator, "Demo", 1));
        String key = UUID.randomUUID().toString();

        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> payments.startPayment(brand, campaign, key))
                    .isInstanceOf(CampaignResponseStateException.class);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_payment WHERE campaign_id = ?", Long.class, campaign))
                .isZero();
        assertThat(transactionCount(campaign, "CHARGE")).isZero();

        when(campaigns.payability(eq(brand), eq(campaign), any(Instant.class))).thenReturn(
                new CampaignPayability(true, CampaignStatus.AWAITING_PAYMENT,
                        20003L, Instant.now().plusSeconds(60), brand, creator, "Demo", 1));
        assertThat(payments.startPayment(brand, campaign, key).checkoutUrl()).isNotBlank();
        assertThat(transactionCount(campaign, "CHARGE")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({
            "HELD, SUCCEEDED, payment.escrow-held, ESCROW_HELD",
            "PENDING, FAILED, payment.charge-failed, PAYMENT_FAILED",
            "REFUNDED, SUCCEEDED, payment.charge-received-not-held, PAYMENT_REFUNDED"
    })
    void demoCheckoutAndRepeatedReconciliationPersistOneOutcome(String escrowStatus,
            PaymentTransactionStatus chargeStatus, String event, String auditAction) throws Exception {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        long campaign = payableCampaign(brand, creator);
        when(campaigns.payability(eq(brand), eq(campaign), any(Instant.class))).thenReturn(new CampaignPayability(
                true, CampaignStatus.AWAITING_PAYMENT, 20003L, Instant.now().plusSeconds(60), brand, creator, "Demo", 1));
        CampaignStatus decisionStatus = "HELD".equals(escrowStatus) ? CampaignStatus.ACTIVE : CampaignStatus.EXPIRED;
        when(campaigns.paymentState(campaign)).thenReturn(
                new CampaignPaymentState(campaign, "Demo", brand, creator, decisionStatus));
        boolean late = "REFUNDED".equals(escrowStatus);
        when(campaigns.activate(eq(campaign), anyLong(), eq(20003L))).thenReturn(new ActivationResult(
                late ? ActivationResult.Outcome.REFUSED : ActivationResult.Outcome.ACTIVATED,
                late ? "WINDOW_CLOSED" : null, decisionStatus, 2));

        String key = UUID.randomUUID().toString();
        String checkout = payments.startPayment(brand, campaign, key).checkoutUrl();
        assertThat(payments.startPayment(brand, campaign, key).checkoutUrl()).isEqualTo(checkout);
        String reference = URI.create(checkout).getQuery().substring("externalId=".length());
        submit(reference, chargeStatus == PaymentTransactionStatus.FAILED ? DECLINED_CARD : APPROVED_CARD);
        var result = payments.reconcile(reference).orElseThrow();
        assertThat(payments.reconcile(reference)).contains(result);
        assertThat(result.status()).isEqualTo(chargeStatus);
        assertThat(result.held()).isEqualTo("HELD".equals(escrowStatus));

        if (late) {
            assertThat(jdbc.queryForObject("SELECT r.status FROM escrow_refund_operation r "
                    + "JOIN payment_transaction t ON t.id = r.charge_transaction_id WHERE t.provider_ref = ?",
                    String.class, reference)).isEqualTo("AUTHORIZED");
            assertThat(transactionCount(campaign, "REFUND")).isZero();
            refundJob.processRefunds();
        }

        assertThat(jdbc.queryForObject("SELECT status FROM escrow_payment WHERE campaign_id = ?", String.class, campaign))
                .isEqualTo(escrowStatus);
        assertThat(transactionCount(campaign, "CHARGE")).isEqualTo(1);
        assertThat(transactionCount(campaign, "REFUND")).isEqualTo(late ? 1 : 0);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM audit_log WHERE entity_type = 'campaign' AND entity_id = ? AND action = ?
                """, Long.class, campaign, auditAction)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox WHERE payload->>'campaignId' = ? AND type = ?
                """, Long.class, Long.toString(campaign), event))
                .isEqualTo(1);
    }

    private void submit(String reference, String card) throws Exception {
        var page = mvc.perform(get(CHECKOUT_PATH).param("externalId", reference))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(page.getContentAsString()).contains(APPROVED_CARD, DECLINED_CARD);
        var csrf = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(page.getContentAsString());
        assertThat(csrf.find()).isTrue();
        var cookie = page.getCookie("XSRF-TOKEN");
        assertThat(cookie).isNotNull();
        mvc.perform(post(CHECKOUT_PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("externalId", reference).param("card", card).param("_csrf", csrf.group(1)).cookie(cookie))
                .andExpect(status().isSeeOther());
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.test", role);
    }

    private long payableCampaign(long brand, long creator) {
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Brand', 'M', '1')", brand);
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, price_max_cents)
                VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0)
                """, creator);
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Demo', 'AWAITING_PAYMENT', 20003, 20003, current_date + 1, current_date + 10,
                        now() - interval '2 days', now() - interval '1 day', now() + interval '2 days')
                RETURNING id
                """, Long.class, brand, creator);
    }

    private long transactionCount(long campaign, String type) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM payment_transaction t JOIN escrow_payment e ON t.escrow_id = e.id
                WHERE e.campaign_id = ? AND t.type = ?
                """, Long.class, campaign, type);
    }
}
