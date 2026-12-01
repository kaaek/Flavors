package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.dto.ClaimRequest;
import com.flavors.dto.ClaimResponse;
import com.flavors.platform.web.ProblemException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc
class OfferClaimServiceIT {
    @Autowired
    OfferClaimService claims;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void claimKeys(DynamicPropertyRegistry registry) {
        registry.add("flavors.claim.encryption-key", () -> OfferClaimServiceTest.testKey(1));
        registry.add("flavors.claim.lookup-key", () -> OfferClaimServiceTest.testKey(2));
    }

    @Test
    void simultaneousClaimsShareOneCodeAndStoreOnlyEncryptedPhoneAndKeyedLookup() throws Exception {
        long offerId = liveOffer();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                start.await();
                return claims.claim(offerId, new ClaimRequest("+1 (202) 555-0123", true));
            });
            var second = pool.submit(() -> {
                start.await();
                return claims.claim(offerId, new ClaimRequest("+12025550123", true));
            });
            start.countDown();
            var firstClaim = first.get(20, TimeUnit.SECONDS);
            assertThat(second.get(20, TimeUnit.SECONDS).qrToken()).isEqualTo(firstClaim.qrToken());
            assertThat(claims.get(firstClaim.qrToken()).offer().restaurant()).isEqualTo("Diner Burgers");
            assertThat(claims.get(firstClaim.qrToken()).status()).isEqualTo(ClaimResponse.Status.UNUSED);
            jdbc.update("UPDATE offer_claim SET status = 'REDEEMED' WHERE offer_id = ?", offerId);
            assertThat(claims.get(firstClaim.qrToken()).status()).isEqualTo(ClaimResponse.Status.REDEEMED);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offer_claim WHERE offer_id = ?", Long.class, offerId))
                .isEqualTo(1);
        byte[] ciphertext = jdbc.queryForObject("SELECT phone_enc FROM offer_claim WHERE offer_id = ?", byte[].class,
                offerId);
        assertThat(new String(ciphertext, StandardCharsets.UTF_8)).doesNotContain("+12025550123");
        assertThat(jdbc.queryForObject("SELECT phone_hash FROM offer_claim WHERE offer_id = ?", String.class, offerId))
                .matches("[a-f0-9]{64}");
    }

    @Test
    void aClaimThatWaitsForTheProjectionUpdateSeesTheRemovalWhenItCommits() {
        long offerId = liveOffer();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = transactions.execute(transaction -> {
                jdbc.update("""
                        UPDATE offer_campaign_status SET status = 'REMOVED', campaign_version = 2
                        WHERE campaign_id = (SELECT campaign_id FROM offer WHERE id = ?)
                        """, offerId);
                var attempt = worker.submit(() -> claims.claim(offerId, new ClaimRequest("+12025550123", true)));
                await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity
                            WHERE wait_event_type = 'Lock' AND query ILIKE '%from offer_campaign_status%'
                        )
                        """, Boolean.class));
                return attempt;
            });
            assertThatThrownBy(() -> pending.get(10, TimeUnit.SECONDS))
                    .isInstanceOfSatisfying(ExecutionException.class, error -> assertThat(error.getCause())
                            .isInstanceOfSatisfying(ProblemException.class,
                                    problem -> assertThat(problem.status()).isEqualTo(HttpStatus.CONFLICT)));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offer_claim WHERE offer_id = ?", Long.class, offerId))
                .isZero();
    }

    @Test
    void creatorReconfirmationDoesNotAllowClaims() {
        long offerId = liveOffer();
        jdbc.update("""
                UPDATE offer_campaign_status SET status = 'AWAITING_CREATOR_RECONFIRMATION'
                WHERE campaign_id = (SELECT campaign_id FROM offer WHERE id = ?)
                """, offerId);

        assertThatThrownBy(() -> claims.claim(offerId, new ClaimRequest("+12025550123", true)))
                .isInstanceOfSatisfying(ProblemException.class,
                        problem -> assertThat(problem.status()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offer_claim WHERE offer_id = ?", Long.class, offerId))
                .isZero();
    }

    @Test
    void internalTotalsCountOnlyRedeemedClaimsAndSumTheOriginalBills() throws Exception {
        long offerId = liveOffer();
        long campaignId = jdbc.queryForObject("SELECT campaign_id FROM offer WHERE id = ?", Long.class, offerId);
        long branchId = jdbc.queryForObject("""
                INSERT INTO branch (brand_id, name, location)
                SELECT brand_id, 'Main branch', 'Beirut' FROM campaign WHERE id = ? RETURNING id
                """, Long.class, campaignId);
        claims.claim(offerId, new ClaimRequest("+12025550123", true));
        String firstCode = claims.claim(offerId, new ClaimRequest("+12025550124", true)).qrToken();
        String secondCode = claims.claim(offerId, new ClaimRequest("+12025550125", true)).qrToken();
        recordRedemption(firstCode, branchId, 10_000, 2_000);
        recordRedemption(secondCode, branchId, 15_000, 3_000);

        mvc.perform(get(InternalOffersV1.REDEMPTION_TOTALS_PATH, campaignId)).andExpect(status().isUnauthorized());
        mvc.perform(get(InternalOffersV1.REDEMPTION_TOTALS_PATH, campaignId)
                        .header(InternalOffersV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"redemptions\":2,\"revenueCents\":25000,\"discountCents\":5000}",
                        JsonCompareMode.STRICT));
        mvc.perform(get(InternalOffersV1.REDEMPTION_TOTALS_PATH, Long.MAX_VALUE)
                        .header(InternalOffersV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"redemptions\":0,\"revenueCents\":0,\"discountCents\":0}",
                        JsonCompareMode.STRICT));
    }

    @Test
    void internalDetailsGroupByBranchListTheNewestFirstAndMaskEveryPhone() throws Exception {
        long offerId = liveOffer();
        long campaignId = jdbc.queryForObject("SELECT campaign_id FROM offer WHERE id = ?", Long.class, offerId);
        long hamra = branch(campaignId, "Hamra");
        long verdun = branch(campaignId, "Verdun");
        claims.claim(offerId, new ClaimRequest("+12025550123", true));
        String first = claims.claim(offerId, new ClaimRequest("+12025550124", true)).qrToken();
        String second = claims.claim(offerId, new ClaimRequest("+12025550125", true)).qrToken();
        String third = claims.claim(offerId, new ClaimRequest("+12025550126", true)).qrToken();
        recordRedemption(first, hamra, 10_000, 2_000, "2030-01-02T08:00:00Z");
        recordRedemption(second, verdun, 15_000, 3_000, "2030-01-02T09:00:00Z");
        recordRedemption(third, hamra, 20_000, 4_000, "2030-01-02T10:00:00Z");
        // A refused scan is logged in scan_failure and never counted (EX-F13.1.2).
        jdbc.update("""
                INSERT INTO scan_failure (qr_token, branch_id, bill_cents, reason)
                VALUES (?, ?, 50000, 'ALREADY_USED')
                """, first, hamra);

        mvc.perform(get(InternalOffersV1.REDEMPTION_DETAILS_PATH, campaignId)).andExpect(status().isUnauthorized());
        mvc.perform(get(InternalOffersV1.REDEMPTION_DETAILS_PATH, campaignId)
                        .header(InternalOffersV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"qrCodesIssued":4,
                         "branches":[
                           {"branchId":%1$d,"branchName":"Hamra","redemptions":2,"revenueCents":30000,
                            "discountCents":6000},
                           {"branchId":%2$d,"branchName":"Verdun","redemptions":1,"revenueCents":15000,
                            "discountCents":3000}],
                         "recent":[
                           {"redeemedAt":"2030-01-02T10:00:00Z","branchId":%1$d,"branchName":"Hamra","billCents":20000,
                            "discountCents":4000,"maskedPhone":"+1 ********26"},
                           {"redeemedAt":"2030-01-02T09:00:00Z","branchId":%2$d,"branchName":"Verdun","billCents":15000,
                            "discountCents":3000,"maskedPhone":"+1 ********25"},
                           {"redeemedAt":"2030-01-02T08:00:00Z","branchId":%1$d,"branchName":"Hamra","billCents":10000,
                            "discountCents":2000,"maskedPhone":"+1 ********24"}]}
                        """.formatted(hamra, verdun), JsonCompareMode.STRICT))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain("5550124", "5550125", "5550126"));
        mvc.perform(get(InternalOffersV1.REDEMPTION_DETAILS_PATH, Long.MAX_VALUE)
                        .header(InternalOffersV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"qrCodesIssued\":0,\"branches\":[],\"recent\":[]}",
                        JsonCompareMode.STRICT));
    }

    @Test
    void internalDetailsListOnlyTheLatestFiftyRedemptions() throws Exception {
        long offerId = liveOffer();
        long campaignId = jdbc.queryForObject("SELECT campaign_id FROM offer WHERE id = ?", Long.class, offerId);
        long branchId = branch(campaignId, "Hamra");
        jdbc.update("UPDATE offer SET per_person_limit = 100 WHERE id = ?", offerId);
        for (int i = 0; i < RedemptionDetailsService.RECENT_LIMIT + 1; i++) {
            String code = claims.claim(offerId, new ClaimRequest("+12025550123", true)).qrToken();
            recordRedemption(code, branchId, 1_000 + i, 100, "2030-01-02T08:00:00Z");
        }

        mvc.perform(get(InternalOffersV1.REDEMPTION_DETAILS_PATH, campaignId)
                        .header(InternalOffersV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.qrCodesIssued").value(RedemptionDetailsService.RECENT_LIMIT + 1))
                .andExpect(jsonPath("$.branches[0].redemptions").value(RedemptionDetailsService.RECENT_LIMIT + 1))
                .andExpect(jsonPath("$.recent.length()").value(RedemptionDetailsService.RECENT_LIMIT))
                // Same time: the later redemption comes first.
                .andExpect(jsonPath("$.recent[0].billCents").value(1_000 + RedemptionDetailsService.RECENT_LIMIT));
    }

    private long branch(long campaignId, String name) {
        return jdbc.queryForObject("""
                INSERT INTO branch (brand_id, name, location)
                SELECT brand_id, ?, 'Beirut' FROM campaign WHERE id = ? RETURNING id
                """, Long.class, name, campaignId);
    }

    private void recordRedemption(String code, long branchId, long bill, long discount, String redeemedAt) {
        recordRedemption(code, branchId, bill, discount);
        jdbc.update("""
                UPDATE redemption SET redeemed_at = CAST(? AS timestamptz)
                WHERE claim_id = (SELECT id FROM offer_claim WHERE qr_token = ?)
                """, redeemedAt, code);
    }

    private void recordRedemption(String code, long branchId, long bill, long discount) {
        jdbc.update("UPDATE offer_claim SET status = 'REDEEMED' WHERE qr_token = ?", code);
        jdbc.update("""
                INSERT INTO redemption (claim_id, offer_id, campaign_id, creator_id, brand_id, branch_id,
                    bill_cents, discount_cents)
                SELECT q.id, o.id, c.id, c.creator_id, c.brand_id, ?, ?, ?
                FROM offer_claim q JOIN offer o ON q.offer_id = o.id JOIN campaign c ON o.campaign_id = c.id
                WHERE q.qr_token = ?
                """, branchId, bill, discount, code);
    }

    private long liveOffer() {
        long brand = user("BRAND");
        jdbc.update("""
                INSERT INTO brand (user_id, business_name, contact_person, phone)
                VALUES (?, 'Diner Burgers', 'Contact', '+12025550123')
                """, brand);
        long creator = user("CREATOR");
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents, verification_status, storefront_slug)
                VALUES (?, 'Creator', 'Burgers', 'Beirut', 1000, 5000, 'APPROVED', ?)
                """, creator, "claim-test-" + creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, start_date, last_posting_date)
                VALUES (?, ?, 'Offer claim test', 'ACTIVE', 25000, current_date, current_date + 7) RETURNING id
                """, Long.class, brand, creator);
        jdbc.update("""
                INSERT INTO offer_campaign_status (campaign_id, brand_id, creator_id, status, campaign_version, changed_at)
                VALUES (?, ?, ?, 'ACTIVE', 1, now())
                """, campaign, brand, creator);
        return jdbc.queryForObject("""
                INSERT INTO offer (campaign_id, discount_percent, expires_at)
                VALUES (?, 20, now() + interval '7 days') RETURNING id
                """, Long.class, campaign);
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role, status)
                VALUES (?, 'hash', ?, 'ACTIVE') RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role);
    }
}
