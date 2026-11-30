package com.flavors.payment.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.flavors.TestcontainersConfiguration;
import com.flavors.dto.CurrentUser;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.enums.Role;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.campaign.service.ProofReviewService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.payout.mode=simulated", "flavors.payout.processing-cron=-",
        "flavors.escrow.release-deadline-cron=-"})
@AutoConfigureMockMvc
class EscrowReadApiIT {
    private static final String PAYMENTS = "/api/creator/payments";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ProofReviewService reviews;
    @Autowired InProcessBus bus;
    @Autowired EscrowPayoutService payouts;
    @Autowired EscrowReleaseOperationRepository operations;
    @Autowired PaymentTransactionRepository transactions;
    @Autowired TransactionTemplate tx;

    @ParameterizedTest
    @EnumSource(PayoutStatus.class)
    void owningBrandAndCreatorReadTheSameSnapshotAndAccurateProgress(PayoutStatus status) throws Exception {
        Fixture f = fixture();
        reviews.review(f.brand(), f.campaign(), f.submission(), new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
        bus.drain();
        long id = operations.findByEscrowId(f.escrow()).orElseThrow().getId();
        if (status == PayoutStatus.CONFIRMED) {
            assertThat(payouts.processOperation(id)).isTrue();
            bus.drain();
        } else if (status != PayoutStatus.AUTHORIZED) {
            tx.executeWithoutResult(s -> {
                var op = operations.findById(id).orElseThrow();
                var payment = transactions.saveAndFlush(new PaymentTransaction(f.escrow(), PaymentTransactionType.RELEASE,
                        op.getCreatorNetCents(), null, op.getOperationKey()));
                Instant now = Instant.now();
                op.beginDispatch("SIMULATED", "private-destination", payment.getId(), UUID.randomUUID(), now.plusSeconds(120), now);
                operations.flush(); // Persist UNKNOWN before a subsequent provider-outcome transition, as production does.
                if (status == PayoutStatus.SUBMITTED) op.recordSubmitted("private-reference", now);
                if (status == PayoutStatus.UNKNOWN) op.recordUnknown("PRIVATE_ERROR", now.plusSeconds(60), now);
                if (status == PayoutStatus.FAILED) op.recordFailed("PRIVATE_ERROR", false, null, now);
            });
        }
        for (Role role : new Role[]{Role.BRAND, Role.CREATOR}) {
            var response = mvc.perform(get(path(f, role)).with(user(principal(f, role))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.campaignId").value(f.campaign()))
                    .andExpect(jsonPath("$.amountCents").value(20003))
                    .andExpect(jsonPath("$.creatorGrossCents").value(20003))
                    .andExpect(jsonPath("$.refundedCents").value(0))
                    .andExpect(jsonPath("$.feeCents").value(3000))
                    .andExpect(jsonPath("$.creatorNetCents").value(17003))
                    .andExpect(jsonPath("$.payoutStatus").value(status.name()))
                    .andExpect(jsonPath("$.status").value(status == PayoutStatus.CONFIRMED ? "RELEASED" : "HELD"))
                    .andExpect(jsonPath("$.authorizationSource").value("APPROVAL"))
                    .andExpect(jsonPath("$.simulated").value(true))
                    .andExpect(jsonPath("$.authorizedAt").isString())
                    .andExpect(jsonPath("$.payoutAvailable").value(true))
                    .andReturn().getResponse().getContentAsString();
            assertThat(response).doesNotContain("private-destination", "private-reference", "PRIVATE_ERROR",
                    "operationKey", "providerRef", "payoutProvider", "destinationRef", "leaseToken", "lastErrorCode",
                    "paymentTransactionId", "dispatchAttempts", "secret", "credential");
            if (status == PayoutStatus.CONFIRMED) {
                assertThat(response).contains("\"moneyOutcome\":\"RELEASED\"");
            } else {
                assertThat(response).contains("\"moneyOutcome\":null");
            }
        }
    }

    @ParameterizedTest
    @EnumSource(EscrowStatus.class)
    void readsLegacyEscrowWhenNoPayoutOperationExists(EscrowStatus state) throws Exception {
        Fixture f = fixture();
        jdbc.update("""
                UPDATE escrow_payment SET status = ?, fee_cents = ?, creator_net_cents = ?, refunded_cents = ?,
                    held_at = CASE WHEN ? THEN held_at ELSE NULL END,
                    released_at = CASE WHEN ? THEN now() ELSE NULL END
                WHERE id = ?
                """, state.name(), state == EscrowStatus.RELEASED ? 3000 : 0,
                state == EscrowStatus.RELEASED ? 17003 : 0, state == EscrowStatus.REFUNDED ? 20003 : 0,
                state != EscrowStatus.PENDING, state == EscrowStatus.RELEASED, f.escrow());
        var response = mvc.perform(get(path(f, Role.BRAND)).with(user(principal(f, Role.BRAND))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(state.name()))
                .andExpect(jsonPath("$.amountCents").value(20003))
                .andExpect(jsonPath("$.payoutStatus").isEmpty()).andExpect(jsonPath("$.simulated").isEmpty());
        if (state == EscrowStatus.RELEASED) {
            response.andExpect(jsonPath("$.feeCents").value(3000)).andExpect(jsonPath("$.creatorNetCents").value(17003));
        } else {
            response.andExpect(jsonPath("$.feeCents").isEmpty()).andExpect(jsonPath("$.creatorNetCents").isEmpty());
        }
    }

    @Test
    void timerCAuthorizationAndFrozenRejectionAreVisibleWithoutAPayoutClaim() throws Exception {
        Fixture timer = fixture();
        jdbc.update("UPDATE campaign SET proof_review_deadline = now() - interval '1 second' WHERE id = ?", timer.campaign());
        assertThat(reviews.authorizeOverdue(timer.campaign())).isTrue();
        bus.drain();
        mvc.perform(get(path(timer, Role.CREATOR)).with(user(principal(timer, Role.CREATOR))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.authorizationSource").value("TIMER_C"))
                .andExpect(jsonPath("$.payoutStatus").value("AUTHORIZED"))
                .andExpect(jsonPath("$.status").value("HELD")).andExpect(jsonPath("$.confirmedAt").isEmpty());
        Fixture rejected = fixture();
        reviews.review(rejected.brand(), rejected.campaign(), rejected.submission(),
                new ProofReviewRequest(ProofReviewDecision.REJECTED, "Missing"));
        bus.drain();
        mvc.perform(get(path(rejected, Role.CREATOR)).with(user(principal(rejected, Role.CREATOR))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FROZEN"))
                .andExpect(jsonPath("$.payoutStatus").isEmpty());
    }

    @Test
    void ownershipRolesAnonymousAndDraftVisibilityRemainProtected() throws Exception {
        Fixture f = fixture();
        mvc.perform(get(path(f, Role.BRAND)).with(user(new CurrentUser(f.brand() + 10000, "other@example.com", Role.BRAND, "x", true))))
                .andExpect(status().isNotFound());
        mvc.perform(get(path(f, Role.CREATOR)).with(user(new CurrentUser(f.creator() + 10000, "other@example.com", Role.CREATOR, "x", true))))
                .andExpect(status().isNotFound());
        mvc.perform(get(path(f, Role.BRAND)).with(user(principal(f, Role.CREATOR)))).andExpect(status().isForbidden());
        mvc.perform(get(path(f, Role.CREATOR)).with(user(principal(f, Role.BRAND)))).andExpect(status().isForbidden());
        mvc.perform(get(path(f, Role.BRAND))).andExpect(status().isUnauthorized());
        jdbc.update("UPDATE campaign SET status = 'DRAFT' WHERE id = ?", f.campaign());
        mvc.perform(get(path(f, Role.CREATOR)).with(user(principal(f, Role.CREATOR)))).andExpect(status().isNotFound());
    }

    @Test
    void creatorListsOnlyTheirCampaignsWithBoundedAndStablePages() throws Exception {
        Fixture owner = fixture();
        Fixture stranger = fixture();
        long awaiting = campaign(owner, "First payment", "AWAITING_PAYMENT");
        campaign(owner, "Private draft", "DRAFT");
        var creator = user(principal(owner, Role.CREATOR));

        mvc.perform(get(PAYMENTS).param("page", "0").param("size", "1")
                        .param("creatorId", Long.toString(stranger.creator())).with(creator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(1)).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2)).andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].campaignId").value(awaiting))
                .andExpect(jsonPath("$.content[0].name").value("First payment"))
                .andExpect(jsonPath("$.content[0].brandName").value("Brand"))
                .andExpect(jsonPath("$.content[0].campaignStatus").value("AWAITING_PAYMENT"))
                .andExpect(jsonPath("$.content[0].agreedPriceCents").value(20003))
                .andExpect(jsonPath("$.content[0].escrow").isEmpty());
        mvc.perform(get(PAYMENTS).param("page", "1").param("size", "1").with(creator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].campaignId").value(owner.campaign()))
                .andExpect(jsonPath("$.content[0].escrow.amountCents").value(20003))
                .andExpect(jsonPath("$.content[0].escrow.status").value("HELD"));
        mvc.perform(get(PAYMENTS).param("page", "2").param("size", "1").with(creator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(2));
        mvc.perform(get(PAYMENTS).param("size", "101").with(creator)).andExpect(status().isBadRequest());
        mvc.perform(get(PAYMENTS).param("page", "-1").with(creator)).andExpect(status().isBadRequest());
        mvc.perform(get(PAYMENTS + "/{id}", awaiting).with(creator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.escrow").isEmpty());
        mvc.perform(get(PAYMENTS + "/{id}", stranger.campaign()).with(creator)).andExpect(status().isNotFound());
        mvc.perform(get(path(stranger, Role.CREATOR)).with(creator)).andExpect(status().isNotFound());
    }

    @Test
    void creatorListAndDetailApplyRoleRestrictions() throws Exception {
        Fixture f = fixture();
        var admin = user(new CurrentUser(userId("ADMIN"), "admin@example.com", Role.ADMIN, "x", true));
        for (String endpoint : new String[]{PAYMENTS, PAYMENTS + "/" + f.campaign()}) {
            mvc.perform(get(endpoint)).andExpect(status().isUnauthorized());
            mvc.perform(get(endpoint).with(user(principal(f, Role.BRAND)))).andExpect(status().isForbidden());
            mvc.perform(get(endpoint).with(admin)).andExpect(status().isForbidden());
        }
    }

    @Test
    void creatorPaymentReadsTheCurrentChargeAttemptWithoutExposingItsReference() throws Exception {
        Fixture f = fixture();
        long campaign = campaign(f, "Collection attempt", "AWAITING_PAYMENT");
        String ref = UUID.randomUUID().toString();
        long escrow = jdbc.queryForObject("""
                INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, provider_payment_id)
                VALUES (?, ?, 20003, 'collection', ?) RETURNING id
                """, Long.class, campaign, f.creator(), ref);
        var charge = transactions.saveAndFlush(new PaymentTransaction(escrow, PaymentTransactionType.CHARGE,
                20003, ref, "private-charge-key"));
        var creator = user(principal(f, Role.CREATOR));
        mvc.perform(get(PAYMENTS + "/{id}", campaign).with(creator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.escrow.status").value("PENDING"))
                .andExpect(jsonPath("$.escrow.chargeStatus").value("PENDING"))
                .andExpect(jsonPath("$.escrow.moneyOutcome").isEmpty());
        charge.fail();
        transactions.saveAndFlush(charge);
        String response = mvc.perform(get(PAYMENTS).with(creator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].escrow.chargeStatus").value("FAILED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain(ref, "private-charge-key", "providerRef", "idempotencyKey");
    }

    private long campaign(Fixture owner, String name, String status) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date, payment_deadline)
                VALUES (?, ?, ?, ?, 20003, 20003, current_date, current_date, now() + interval '1 day') RETURNING id
                """, Long.class, owner.brand(), owner.creator(), name, status);
    }

    private String path(Fixture f, Role role) { return "/api/" + role.name().toLowerCase() + "/campaigns/" + f.campaign() + "/escrow"; }
    private CurrentUser principal(Fixture f, Role role) {
        return new CurrentUser(role == Role.BRAND ? f.brand() : f.creator(), "owner@example.com", role, "x", true);
    }
    private Fixture fixture() {
        long brand = userId("BRAND"); long creator = userId("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Brand', 'K', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, price_max_cents) "
                + "VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date, proof_review_deadline)
                VALUES (?, ?, 'Escrow API', 'PROOF_SUBMITTED', 20003, 20003, current_date, current_date,
                    now() + interval '5 days') RETURNING id
                """, Long.class, brand, creator);
        long escrow = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 20003, 'collection', 'HELD', now()) RETURNING id", Long.class, campaign, creator);
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, campaign);
        // The proof campaign accepted (saga S2): what Timer C is decided on.
        jdbc.update("UPDATE campaign SET current_submission_id = ?, current_submission_round = 1 WHERE id = ?",
                submission, campaign);
        return new Fixture(brand, creator, campaign, escrow, submission);
    }
    private long userId(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }
    private record Fixture(long brand, long creator, long campaign, long escrow, long submission) {}
}
