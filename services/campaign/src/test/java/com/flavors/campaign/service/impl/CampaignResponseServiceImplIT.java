package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.dto.CounterOfferRequest;
import com.flavors.campaign.dto.DeliverableItem;
import com.flavors.entity.AppUser;
import com.flavors.enums.Role;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.CampaignResponseStateException;
import com.flavors.exception.SocialAccountDisconnectedException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.repository.AppUserRepository;
import com.flavors.campaign.service.CampaignResponseService;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.campaign.service.CampaignCancellationService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Responding to a campaign request (UC-F4.1), run against the real database: the answers, the counter-offer,
 * Timer A, the audit rows, and what happens when two calls hit the same campaign at once.
 *
 * <p>The scheduled expiry job may run while these tests do, so the Timer A tests check the final state of
 * their own campaign and never how many campaigns one call expired.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class CampaignResponseServiceImplIT {

    private static final long PRICE = 50_000L;

    @Autowired
    CampaignResponseService service;

    @Autowired
    CampaignFacade campaignFacade;

    @Autowired
    CampaignCancellationService cancellations;

    @Autowired
    AdminCampaignService adminCampaigns;

    @Autowired
    AppUserRepository users;

    @Autowired
    JdbcTemplate jdbc;

    /** A creator with one CONNECTED Instagram account, so she can accept a campaign (FT-68). */
    private long newCreator() {
        long id = newCreatorWithoutAccount();
        jdbc.update("INSERT INTO social_account (creator_id, platform, external_id, status) VALUES (?, 'INSTAGRAM', ?, 'CONNECTED')",
                id, UUID.randomUUID().toString());
        return id;
    }

    /** A creator with no social account at all: she can't accept until she connects one (FT-68). */
    private long newCreatorWithoutAccount() {
        long id = users.save(new AppUser(UUID.randomUUID() + "@test.local", "{noop}not-a-real-hash", Role.CREATOR)).getId();
        jdbc.update("""
                INSERT INTO creator_profile
                    (user_id, display_name, food_category, location, price_min_cents, price_max_cents)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, "Lara", "Burgers", "Beirut", 1000L, 5000L);
        return id;
    }

    private long newBrand() {
        long id = users.save(new AppUser(UUID.randomUUID() + "@test.local", "{noop}not-a-real-hash", Role.BRAND)).getId();
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'Karim', '70000000')", id);
        return id;
    }

    /** A request the brand sent: AWAITING_CREATOR_RESPONSE with one Instagram reel, answer due in {@code deadlineInSeconds}. */
    private long newRequest(long brand, long creator, long deadlineInSeconds) {
        Timestamp deadline = Timestamp.from(Instant.now().plusSeconds(deadlineInSeconds));
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents,
                                      start_date, last_posting_date, sent_at, response_deadline)
                VALUES (?, ?, 'Summer burgers', 'AWAITING_CREATOR_RESPONSE', ?,
                        current_date + 1, current_date + 10, now() - interval '1 day', ?)
                RETURNING id
                """, Long.class, brand, creator, PRICE, deadline);
        jdbc.update("INSERT INTO campaign_deliverable (campaign_id, platform, type, count) VALUES (?, 'INSTAGRAM', 'REEL', 1)",
                campaign);
        return campaign;
    }

    private long openRequest(long brand, long creator) {
        return newRequest(brand, creator, 2 * 86_400);
    }

    private void makeOverdue(long campaign) {
        jdbc.update("""
                UPDATE campaign SET
                    response_deadline = now() - interval '1 minute',
                    brand_response_deadline = now() - interval '1 minute'
                WHERE id = ?
                """, campaign);
    }

    private String statusOf(long campaign) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, campaign);
    }

    private Long agreedPriceOf(long campaign) {
        return jdbc.queryForObject("SELECT agreed_price_cents FROM campaign WHERE id = ?", Long.class, campaign);
    }

    private long auditCount(String action, long campaign) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = ? AND entity_type = 'campaign' AND entity_id = ?",
                Long.class, action, campaign);
    }

    private long notificationCount(long user, long campaign, String type) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notification WHERE user_id = ? AND campaign_id = ? AND type = ?",
                Long.class, user, campaign, type);
    }

    // TC-F4.1.1
    @Test
    void acceptingWithinThreeDaysMovesTheCampaignToAwaitingPayment() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);

        service.acceptCampaign(lara, campaign);

        assertThat(statusOf(campaign)).isEqualTo("AWAITING_PAYMENT");
        assertThat(agreedPriceOf(campaign)).isEqualTo(PRICE);
        assertThat(jdbc.queryForObject("SELECT payment_deadline IS NOT NULL FROM campaign WHERE id = ?", Boolean.class, campaign))
                .isTrue();
        assertThat(auditCount("CAMPAIGN_ACCEPTED", campaign)).isEqualTo(1);
        assertThat(notificationCount(brand, campaign, "CAMPAIGN_ACCEPTED")).isEqualTo(1);
    }

    // TC-F4.1.2
    @Test
    void rejectingMeansTheCampaignDoesNotStart() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);

        service.rejectCampaign(lara, campaign);

        assertThat(statusOf(campaign)).isEqualTo("REJECTED");
        assertThat(agreedPriceOf(campaign)).isNull();
        assertThat(auditCount("CAMPAIGN_REJECTED", campaign)).isEqualTo(1);
        assertThat(notificationCount(brand, campaign, "CAMPAIGN_REJECTED")).isEqualTo(1);
    }

    // TC-F4.1.3
    @Test
    void aDeclinedCounterOfferClosesTheRequestAndTellsTheCreator() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);
        service.submitCounterOffer(lara, campaign, new CounterOfferRequest(65_000L, null));
        assertThat(notificationCount(brand, campaign, "COUNTER_OFFER_RECEIVED")).isEqualTo(1);

        service.declineCounterOffer(brand, campaign);

        assertThat(statusOf(campaign)).isEqualTo("DECLINED");
        assertThat(agreedPriceOf(campaign)).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM counter_offer WHERE campaign_id = ?", String.class, campaign))
                .isEqualTo("DECLINED");
        assertThat(notificationCount(lara, campaign, "COUNTER_OFFER_DECLINED")).isEqualTo(1);
        assertThat(auditCount("COUNTER_OFFER_DECLINED", campaign)).isEqualTo(1);
    }

    // The two read endpoints run in read-only transactions, where PostgreSQL refuses SELECT ... FOR UPDATE.
    @Test
    void theCounterOfferCanBeReadByItsCreatorAndItsBrandAndByNobodyElse() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);
        service.submitCounterOffer(lara, campaign, new CounterOfferRequest(65_000L, null));

        var seenByCreator = service.getCounterOfferForCreator(lara, campaign);
        var seenByBrand = service.getCounterOfferForBrand(brand, campaign);

        assertThat(seenByCreator.priceCents()).isEqualTo(65_000L);
        assertThat(seenByCreator.campaignId()).isEqualTo(campaign);
        assertThat(seenByBrand.priceCents()).isEqualTo(65_000L);
        assertThat(seenByBrand.campaignId()).isEqualTo(campaign);
        assertThatThrownBy(() -> service.getCounterOfferForCreator(newCreator(), campaign))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> service.getCounterOfferForBrand(newBrand(), campaign))
                .isInstanceOf(CampaignNotFoundException.class);
    }

    // TC-F4.1.4
    @Test
    void confirmationMakesAnApprovedCounterOfferPayableAtTheAgreedTerms() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);

        service.submitCounterOffer(lara, campaign,
                new CounterOfferRequest(65_000L, List.of(new DeliverableItem("Instagram", "Story", 2))));
        assertThat(statusOf(campaign)).isEqualTo("COUNTERED");
        assertThat(jdbc.queryForObject("SELECT status FROM counter_offer WHERE campaign_id = ?", String.class, campaign))
                .isEqualTo("PENDING");

        service.approveCounterOffer(brand, campaign);

        assertThat(statusOf(campaign)).isEqualTo("AWAITING_CREATOR_RECONFIRMATION");
        assertThat(campaignFacade.payability(brand, campaign, Instant.now()).payable()).isFalse();
        assertThat(campaignFacade.activate(campaign, Long.MAX_VALUE, 65_000L).reason())
                .isEqualTo("NOT_AWAITING_PAYMENT");
        assertThat(jdbc.queryForMap("SELECT accepted_at, payment_deadline FROM campaign WHERE id = ?", campaign))
                .containsEntry("accepted_at", null).containsEntry("payment_deadline", null);
        service.confirmCounterOffer(lara, campaign);

        assertThat(statusOf(campaign)).isEqualTo("AWAITING_PAYMENT");
        assertThat(campaignFacade.payability(brand, campaign, Instant.now()).payable()).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT payment_deadline = accepted_at + interval '72 hours' FROM campaign WHERE id = ?
                """, Boolean.class, campaign)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_payment WHERE campaign_id = ?", Long.class, campaign))
                .isZero();
        assertThat(auditCount("COUNTER_OFFER_CONFIRMED", campaign)).isEqualTo(1);
        assertThat(agreedPriceOf(campaign)).isEqualTo(65_000L);
        List<Map<String, Object>> deliverables = jdbc.queryForList(
                "SELECT platform, type, count FROM campaign_deliverable WHERE campaign_id = ?", campaign);
        assertThat(deliverables).hasSize(1);
        assertThat(deliverables.get(0).get("platform")).isEqualTo("INSTAGRAM");
        assertThat(deliverables.get(0).get("type")).isEqualTo("STORY");
        assertThat(((Number) deliverables.get(0).get("count")).intValue()).isEqualTo(2);
        assertThat(auditCount("COUNTER_OFFER_SUBMITTED", campaign)).isEqualTo(1);
        assertThat(auditCount("COUNTER_OFFER_APPROVED", campaign)).isEqualTo(1);
        assertThat(notificationCount(lara, campaign, "COUNTER_OFFER_APPROVED")).isEqualTo(1);
    }

    @Test
    void silenceAfterApprovalExpiresWithoutStartingPayment() {
        long brand = newBrand();
        long creator = newCreator();
        long campaign = openRequest(brand, creator);
        service.submitCounterOffer(creator, campaign, new CounterOfferRequest(65_000L, null));
        service.approveCounterOffer(brand, campaign);
        jdbc.update("UPDATE campaign SET reconfirmation_deadline = now() - interval '1 second' WHERE id = ?", campaign);

        service.expireOverdueCampaignResponses();
        assertThat(statusOf(campaign)).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> service.confirmCounterOffer(creator, campaign))
                .isInstanceOf(CampaignResponseStateException.class);
        assertThat(campaignFacade.payability(brand, campaign, Instant.now()).payable()).isFalse();
        assertThat(notificationCount(creator, campaign, "CAMPAIGN_RESPONSE_EXPIRED")).isEqualTo(1);
        assertThat(notificationCount(brand, campaign, "CAMPAIGN_RESPONSE_EXPIRED")).isEqualTo(1);
    }

    @Test
    void onlyTheAssignedCreatorCanConfirmOrRefuseAndAnEarlierDraftIsPrivate() {
        long brand = newBrand();
        long creator = newCreator();
        long otherCreator = newCreator();
        long campaign = openRequest(brand, creator);
        jdbc.update("UPDATE campaign SET status = 'DRAFT' WHERE id = ?", campaign);
        assertThatThrownBy(() -> service.confirmCounterOffer(creator, campaign))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> service.refuseCounterOffer(creator, campaign))
                .isInstanceOf(CampaignNotFoundException.class);

        jdbc.update("UPDATE campaign SET status = 'AWAITING_CREATOR_RESPONSE' WHERE id = ?", campaign);
        service.submitCounterOffer(creator, campaign, new CounterOfferRequest(65_000L, null));
        service.approveCounterOffer(brand, campaign);
        assertThatThrownBy(() -> service.confirmCounterOffer(otherCreator, campaign))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> service.refuseCounterOffer(otherCreator, campaign))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> service.submitCounterOffer(creator, campaign, new CounterOfferRequest(70_000L, null)))
                .isInstanceOf(CampaignResponseStateException.class);

        service.refuseCounterOffer(creator, campaign);
        assertThat(statusOf(campaign)).isEqualTo("DECLINED");
        assertThat(agreedPriceOf(campaign)).isEqualTo(65_000L);
        assertThat(campaignFacade.payability(brand, campaign, Instant.now()).payable()).isFalse();
        assertThat(auditCount("COUNTER_OFFER_CONFIRMED", campaign)).isZero();
        assertThat(auditCount("COUNTER_OFFER_REFUSED", campaign)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_payment WHERE campaign_id = ?", Long.class, campaign))
                .isZero();
    }

    // TC-F4.1.5
    @Test
    void anUnansweredRequestExpiresAndTheBrandIsTold() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = newRequest(brand, lara, -60);

        service.expireOverdueCampaignResponses();

        assertThat(statusOf(campaign)).isEqualTo("EXPIRED");
        assertThat(agreedPriceOf(campaign)).isNull();
        assertThat(notificationCount(brand, campaign, "CAMPAIGN_RESPONSE_EXPIRED")).isEqualTo(1);
        assertThat(notificationCount(lara, campaign, "CAMPAIGN_RESPONSE_EXPIRED")).isZero();
    }

    // The 3 days cover the whole negotiation: a counter nobody decides on expires too.
    @Test
    void aCounteredRequestNobodyDecidesOnExpiresAndBothSidesAreTold() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);
        service.submitCounterOffer(lara, campaign, new CounterOfferRequest(65_000L, null));
        makeOverdue(campaign);

        service.expireOverdueCampaignResponses();

        assertThat(statusOf(campaign)).isEqualTo("EXPIRED");
        assertThat(agreedPriceOf(campaign)).isNull();
        assertThat(notificationCount(brand, campaign, "CAMPAIGN_RESPONSE_EXPIRED")).isEqualTo(1);
        assertThat(notificationCount(lara, campaign, "CAMPAIGN_RESPONSE_EXPIRED")).isEqualTo(1);
    }

    @Test
    void aRequestStillInsideTheThreeDaysIsNotExpired() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);

        service.expireOverdueCampaignResponses();

        assertThat(statusOf(campaign)).isEqualTo("AWAITING_CREATOR_RESPONSE");
        assertThat(notificationCount(brand, campaign, "CAMPAIGN_RESPONSE_EXPIRED")).isZero();
    }

    // TC-F4.1.6 and EX-F4.1.4: the second counter finds the request already countered.
    @Test
    void aSecondCounterOfferIsRefused() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);
        service.submitCounterOffer(lara, campaign, new CounterOfferRequest(60_000L, null));

        assertThatThrownBy(() -> service.submitCounterOffer(lara, campaign, new CounterOfferRequest(61_000L, null)))
                .isInstanceOf(CampaignResponseStateException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM counter_offer WHERE campaign_id = ?", Long.class, campaign))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT price_cents FROM counter_offer WHERE campaign_id = ?", Long.class, campaign))
                .isEqualTo(60_000L);
    }

    @Test
    void aCounterOfferMustChangeSomethingAndTheNewPriceMustBePositive() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);

        assertThatThrownBy(() -> service.submitCounterOffer(lara, campaign, new CounterOfferRequest(null, null)))
                .isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> service.submitCounterOffer(lara, campaign, new CounterOfferRequest(0L, null)))
                .isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> service.submitCounterOffer(lara, campaign, new CounterOfferRequest(PRICE, null)))
                .isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> service.submitCounterOffer(lara, campaign,
                new CounterOfferRequest(null, List.of(new DeliverableItem("Tiktok", "Dance", 1)))))
                .isInstanceOf(ValidationFailedException.class);

        assertThat(statusOf(campaign)).isEqualTo("AWAITING_CREATOR_RESPONSE");
    }

    @Test
    void aLateAnswerIsRefused() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = newRequest(brand, lara, -60);

        assertThatThrownBy(() -> service.acceptCampaign(lara, campaign))
                .isInstanceOf(CampaignResponseStateException.class);

        assertThat(statusOf(campaign)).isNotEqualTo("AWAITING_PAYMENT");
    }

    // FT-68: without a CONNECTED account the creator can't accept, and nothing changes.
    @Test
    void acceptingWithoutAConnectedAccountIsRefusedAndNothingChanges() {
        long brand = newBrand();
        long creator = newCreatorWithoutAccount();
        long campaign = openRequest(brand, creator);

        assertThatThrownBy(() -> service.acceptCampaign(creator, campaign))
                .isInstanceOf(SocialAccountDisconnectedException.class);

        assertThat(statusOf(campaign)).isEqualTo("AWAITING_CREATOR_RESPONSE");
        assertThat(auditCount("CAMPAIGN_ACCEPTED", campaign)).isZero();
        assertThat(notificationCount(brand, campaign, "CAMPAIGN_ACCEPTED")).isZero();
    }

    @Test
    void rejectingStillWorksWithoutAConnectedAccount() {
        long brand = newBrand();
        long creator = newCreatorWithoutAccount();
        long campaign = openRequest(brand, creator);

        service.rejectCampaign(creator, campaign);

        assertThat(statusOf(campaign)).isEqualTo("REJECTED");
        assertThat(auditCount("CAMPAIGN_REJECTED", campaign)).isEqualTo(1);
    }

    @Test
    void counterOfferingStillWorksWithoutAConnectedAccount() {
        long brand = newBrand();
        long creator = newCreatorWithoutAccount();
        long campaign = openRequest(brand, creator);

        service.submitCounterOffer(creator, campaign, new CounterOfferRequest(65_000L, null));

        assertThat(statusOf(campaign)).isEqualTo("COUNTERED");
        assertThat(notificationCount(brand, campaign, "COUNTER_OFFER_RECEIVED")).isEqualTo(1);
    }

    // The deadline is checked before the account: an expired request says so, whatever her accounts are.
    @Test
    void anExpiredRequestWithoutAConnectedAccountGivesTheDeadlineError() {
        long brand = newBrand();
        long creator = newCreatorWithoutAccount();
        long campaign = newRequest(brand, creator, -60);

        assertThatThrownBy(() -> service.acceptCampaign(creator, campaign))
                .isInstanceOf(CampaignResponseStateException.class)
                .hasMessageContaining("deadline");

        assertThat(statusOf(campaign)).isEqualTo("AWAITING_CREATOR_RESPONSE");
    }

    @Test
    void theBrandCannotDecideOnACounterOfferAfterTheDeadline() {
        long brand = newBrand();
        long lara = newCreator();
        long campaign = openRequest(brand, lara);
        service.submitCounterOffer(lara, campaign, new CounterOfferRequest(65_000L, null));
        makeOverdue(campaign);

        assertThatThrownBy(() -> service.approveCounterOffer(brand, campaign))
                .isInstanceOf(CampaignResponseStateException.class);

        assertThat(statusOf(campaign)).isNotEqualTo("AWAITING_PAYMENT");
        assertThat(agreedPriceOf(campaign)).isNull();
    }

    // NF-1: someone else's campaign, and a draft that names her, look exactly like a campaign that does not exist.
    @Test
    void anotherCreatorsOrBrandsCampaignAndADraftAreNotFound() {
        long brand = newBrand();
        long lara = newCreator();
        long otherCreator = newCreator();
        long otherBrand = newBrand();
        long campaign = openRequest(brand, lara);
        service.submitCounterOffer(lara, campaign, new CounterOfferRequest(60_000L, null));
        long draft = openRequest(brand, lara);
        jdbc.update("UPDATE campaign SET status = 'DRAFT' WHERE id = ?", draft);

        assertThatThrownBy(() -> service.rejectCampaign(otherCreator, campaign))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> service.approveCounterOffer(otherBrand, campaign))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> service.acceptCampaign(lara, draft))
                .isInstanceOf(CampaignNotFoundException.class);

        assertThat(statusOf(campaign)).isEqualTo("COUNTERED");
    }

    // ---- two calls on the same campaign at once: exactly one wins, and the final state agrees with it ----

    @ParameterizedTest
    @ValueSource(strings = {"approve", "decline", "confirm"})
    void aLateDecisionCannotBeatExpiry(String action) throws Exception {
        long brand = newBrand();
        long creator = newCreator();
        long campaign = openRequest(brand, creator);
        service.submitCounterOffer(creator, campaign, new CounterOfferRequest(65_000L, null));
        if (action.equals("confirm")) {
            service.approveCounterOffer(brand, campaign);
            jdbc.update("UPDATE campaign SET reconfirmation_deadline = ? WHERE id = ?",
                    Timestamp.from(Instant.now().minusSeconds(1)), campaign);
        } else {
            jdbc.update("UPDATE campaign SET brand_response_deadline = ? WHERE id = ?",
                    Timestamp.from(Instant.now().minusSeconds(1)), campaign);
        }
        Runnable decision = switch (action) {
            case "approve" -> () -> service.approveCounterOffer(brand, campaign);
            case "decline" -> () -> service.declineCounterOffer(brand, campaign);
            default -> () -> service.confirmCounterOffer(creator, campaign);
        };

        try (var pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            var decisionResult = pool.submit(attempt(start, decision));
            var expiry = pool.submit(attempt(start, service::expireOverdueCampaignResponses));
            start.countDown();
            assertThat(decisionResult.get(30, TimeUnit.SECONDS)).isFalse();
            expiry.get(30, TimeUnit.SECONDS);
        }
        assertThat(statusOf(campaign)).isEqualTo("EXPIRED");
        assertThat(auditCount("CAMPAIGN_RESPONSE_EXPIRED", campaign)).isEqualTo(1);
        assertThat(auditCount("COUNTER_OFFER_CONFIRMED", campaign)).isZero();
        assertThat(auditCount("COUNTER_OFFER_DECLINED", campaign)).isZero();
        assertThat(auditCount("COUNTER_OFFER_APPROVED", campaign)).isEqualTo(action.equals("confirm") ? 1 : 0);
        assertThat(campaignFacade.payability(brand, campaign, Instant.now()).payable()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CANCELLED", "REMOVED"})
    void confirmationAndCampaignClosureSerializeOnTheSameRow(String terminalStatus) throws Exception {
        long brand = newBrand();
        long creator = newCreator();
        long campaign = openRequest(brand, creator);
        service.submitCounterOffer(creator, campaign, new CounterOfferRequest(65_000L, null));
        service.approveCounterOffer(brand, campaign);
        long admin = users.save(new AppUser(UUID.randomUUID() + "@test.local", "{noop}hash", Role.ADMIN)).getId();
        Runnable close = terminalStatus.equals("CANCELLED")
                ? () -> cancellations.cancel(CampaignCancellationService.Side.BRAND, brand, campaign,
                        UUID.randomUUID().toString())
                : () -> adminCampaigns.remove(campaign, admin, "Removed during negotiation");

        boolean confirmed;
        try (var pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            var confirm = pool.submit(attempt(start, () -> service.confirmCounterOffer(creator, campaign)));
            var closure = pool.submit(attempt(start, close));
            start.countDown();
            confirmed = confirm.get(30, TimeUnit.SECONDS);
            assertThat(closure.get(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(statusOf(campaign)).isEqualTo(terminalStatus);
        assertThat(auditCount("COUNTER_OFFER_CONFIRMED", campaign)).isEqualTo(confirmed ? 1 : 0);
        assertThat(notificationCount(brand, campaign, "CAMPAIGN_ACCEPTED")).isEqualTo(confirmed ? 1 : 0);
        assertThat(campaignFacade.payability(brand, campaign, Instant.now()).payable()).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_payment WHERE campaign_id = ?", Long.class, campaign))
                .isZero();
    }

    @Test
    void concurrentConfirmationsStartTimerBOnce() throws Exception {
        long brand = newBrand();
        long creator = newCreator();
        long campaign = openRequest(brand, creator);
        service.submitCounterOffer(creator, campaign, new CounterOfferRequest(65_000L, null));
        service.approveCounterOffer(brand, campaign);

        try (var pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            var first = pool.submit(attempt(start, () -> service.confirmCounterOffer(creator, campaign)));
            var second = pool.submit(attempt(start, () -> service.confirmCounterOffer(creator, campaign)));
            start.countDown();
            assertThat(first.get(30, TimeUnit.SECONDS) ^ second.get(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(statusOf(campaign)).isEqualTo("AWAITING_PAYMENT");
        assertThat(auditCount("COUNTER_OFFER_CONFIRMED", campaign)).isEqualTo(1);
        assertThat(notificationCount(brand, campaign, "CAMPAIGN_ACCEPTED")).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT message FROM notification
                WHERE user_id = ? AND campaign_id = ? AND type = 'CAMPAIGN_ACCEPTED'
                """, String.class, brand, campaign)).contains("Payment is now available.");
    }

    /** Runs the call when the start signal comes; true if it went through, false if the campaign refused it. */
    private static Callable<Boolean> attempt(CountDownLatch start, Runnable call) {
        return () -> {
            start.await();
            try {
                call.run();
                return true;
            } catch (CampaignResponseStateException refused) {
                return false;
            }
        };
    }

    @Test
    void acceptAndRejectAtTheSameTimeHaveOneWinner() throws Exception {
        long brand = newBrand();
        long lara = newCreator();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 8; round++) {
                long campaign = openRequest(brand, lara);
                CountDownLatch start = new CountDownLatch(1);
                Future<Boolean> accept = pool.submit(attempt(start, () -> service.acceptCampaign(lara, campaign)));
                Future<Boolean> reject = pool.submit(attempt(start, () -> service.rejectCampaign(lara, campaign)));
                start.countDown();

                boolean accepted = accept.get(30, TimeUnit.SECONDS);
                boolean rejected = reject.get(30, TimeUnit.SECONDS);

                assertThat(accepted ^ rejected).as("exactly one of accept and reject goes through").isTrue();
                assertThat(statusOf(campaign)).isEqualTo(accepted ? "AWAITING_PAYMENT" : "REJECTED");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void approveAndDeclineAtTheSameTimeHaveOneWinner() throws Exception {
        long brand = newBrand();
        long lara = newCreator();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 8; round++) {
                long campaign = openRequest(brand, lara);
                service.submitCounterOffer(lara, campaign, new CounterOfferRequest(65_000L, null));
                CountDownLatch start = new CountDownLatch(1);
                Future<Boolean> approve = pool.submit(attempt(start, () -> service.approveCounterOffer(brand, campaign)));
                Future<Boolean> decline = pool.submit(attempt(start, () -> service.declineCounterOffer(brand, campaign)));
                start.countDown();

                boolean approved = approve.get(30, TimeUnit.SECONDS);
                boolean declined = decline.get(30, TimeUnit.SECONDS);

                assertThat(approved ^ declined).as("exactly one of approve and decline goes through").isTrue();
                assertThat(statusOf(campaign)).isEqualTo(approved ? "AWAITING_CREATOR_RECONFIRMATION" : "DECLINED");
                // The creator is told about the decision that really happened, and only that one.
                assertThat(notificationCount(lara, campaign, "COUNTER_OFFER_DECLINED")).isEqualTo(declined ? 1 : 0);
                assertThat(notificationCount(lara, campaign, "COUNTER_OFFER_APPROVED")).isEqualTo(approved ? 1 : 0);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void twoCountersAtTheSameTimeHaveOneWinner() throws Exception {
        long brand = newBrand();
        long lara = newCreator();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 8; round++) {
                long campaign = openRequest(brand, lara);
                CountDownLatch start = new CountDownLatch(1);
                Future<Boolean> first = pool.submit(attempt(start,
                        () -> service.submitCounterOffer(lara, campaign, new CounterOfferRequest(60_000L, null))));
                Future<Boolean> second = pool.submit(attempt(start,
                        () -> service.submitCounterOffer(lara, campaign, new CounterOfferRequest(61_000L, null))));
                start.countDown();

                assertThat(first.get(30, TimeUnit.SECONDS) ^ second.get(30, TimeUnit.SECONDS)).isTrue();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM counter_offer WHERE campaign_id = ?", Long.class, campaign))
                        .isEqualTo(1);
                assertThat(statusOf(campaign)).isEqualTo("COUNTERED");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void twoExpiryRunsAtTheSameTimeTellTheBrandOnlyOnce() throws Exception {
        long brand = newBrand();
        long lara = newCreator();
        List<Long> campaigns = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            campaigns.add(newRequest(brand, lara, -60));
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Future<Boolean> first = pool.submit(attempt(start, service::expireOverdueCampaignResponses));
            Future<Boolean> second = pool.submit(attempt(start, service::expireOverdueCampaignResponses));
            start.countDown();
            first.get(60, TimeUnit.SECONDS);
            second.get(60, TimeUnit.SECONDS);

            for (long campaign : campaigns) {
                assertThat(statusOf(campaign)).isEqualTo("EXPIRED");
                assertThat(notificationCount(brand, campaign, "CAMPAIGN_RESPONSE_EXPIRED")).isEqualTo(1);
                assertThat(auditCount("CAMPAIGN_RESPONSE_EXPIRED", campaign)).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
