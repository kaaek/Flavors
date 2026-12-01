package com.flavors.service.impl;

import static com.flavors.support.TestUsers.user;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.internal.v1.InternalOffersV1.BranchTotal;
import com.flavors.dto.ClaimRequest;
import com.flavors.dto.ClaimResponse;
import com.flavors.exception.ScanRejectedException;
import com.flavors.exception.ScanRejectedException.Reason;
import com.flavors.platform.security.CurrentUser;
import com.flavors.platform.security.Role;
import com.flavors.repository.OfferCampaignStatusRepository;
import com.flavors.repository.RedemptionRepository;
import com.flavors.repository.RedemptionRepository.BranchTotals;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@AutoConfigureMockMvc
@Import({RedemptionIT.Database.class, RedemptionIT.FixedTime.class})
class RedemptionIT {
    private static final Instant NOW = Instant.parse("2030-01-07T10:00:00Z"); // Monday noon in Beirut.
    private static final String URL = "/api/brand/redemptions/scan";

    // CI uses the throwaway container. An explicitly provided disposable datasource can run the same tests locally.
    @TestConfiguration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "flavors.test.redemption.local-postgres", havingValue = "false",
            matchIfMissing = true)
    @Import(TestcontainersConfiguration.class)
    static class Database {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedTime {
        @Bean
        Clock scanClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired OfferClaimService claims;
    @Autowired OfferCampaignStatusRepository campaigns;
    @Autowired RedemptionRepository redemptionRows;
    @Autowired RedemptionDetailsService redemptionDetails;
    @Autowired RedemptionService redemptions;
    @Autowired TransactionTemplate transactions;
    @Autowired MockMvc mvc;

    @DynamicPropertySource
    static void claimKeys(DynamicPropertyRegistry registry) {
        registry.add("flavors.claim.encryption-key", () -> OfferClaimServiceTest.testKey(1));
        registry.add("flavors.claim.lookup-key", () -> OfferClaimServiceTest.testKey(2));
    }

    @Test
    void validScansAttributeRedemptionsAndIncreaseOnlyTheirCampaignTotal() throws Exception {
        var f = offer();
        long secondBranch = branch(f.brand());
        var other = offer(f.brand(), secondBranch);
        redemptions.scan(other.brand(), secondBranch, claim(other, "+12025550123"), 4000L);
        assertNoRedemptionTotals(f);
        String token = claim(f, "+12025550123");
        String secondToken = claim(f, "+12025550124");
        assertNoRedemptionTotals(f);
        var before = jdbc.queryForMap("SELECT id, phone_enc, phone_hash FROM offer_claim WHERE qr_token = ?", token);

        mvc.perform(post(URL).with(csrf()).with(user(brandUser(f.brand())))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"qrToken":"%s","branchId":%d,"billCents":10000,"brandId":-1}
                                """.formatted(token, f.branch())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.billCents").value(10000))
                .andExpect(jsonPath("$.discountPercent").value(25))
                .andExpect(jsonPath("$.discountCents").value(2500))
                .andExpect(jsonPath("$.finalCents").value(7500))
                .andExpect(jsonPath("$.redeemedAt").value(NOW.toString()))
                .andExpect(jsonPath("$.qrToken").doesNotExist())
                .andExpect(jsonPath("$.phone").doesNotExist());

        var row = jdbc.queryForMap("SELECT * FROM redemption WHERE offer_id = ?", f.offer());
        assertThat(row).containsAllEntriesOf(Map.of(
                "claim_id", before.get("id"), "offer_id", f.offer(), "campaign_id", f.campaign(),
                "creator_id", f.creator(), "brand_id", f.brand(), "branch_id", f.branch(),
                "bill_cents", 10000L, "discount_cents", 2500L));
        assertThat(jdbc.queryForObject("SELECT redeemed_at FROM redemption WHERE offer_id = ?",
                Timestamp.class, f.offer()).toInstant()).isEqualTo(NOW);
        var after = jdbc.queryForMap("SELECT status, phone_enc, phone_hash FROM offer_claim WHERE qr_token = ?", token);
        assertThat(after).containsEntry("status", "REDEEMED").containsEntry("phone_hash", before.get("phone_hash"));
        assertThat((byte[]) after.get("phone_enc")).isEqualTo((byte[]) before.get("phone_enc"));
        mvc.perform(get("/api/public/claims").header("X-Claim-Token", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REDEEMED"))
                .andExpect(jsonPath("$.phone").doesNotExist());
        assertCampaignTotals(f, 1, 10000, 2500);
        // An idle branch has no row in totalsByBranch, which represents zero redemptions.
        assertBranchTotals(f, tuple(f.branch(), 1L, 10000L, 2500L));

        long secondId = redemptions.scan(f.brand(), secondBranch, secondToken, 6000L).redemptionId();
        assertThat(jdbc.queryForMap("""
                SELECT r.campaign_id, r.creator_id, r.brand_id, r.offer_id, r.claim_id, r.branch_id, c.qr_token
                FROM redemption r JOIN offer_claim c ON c.id = r.claim_id WHERE r.id = ?
                """, secondId)).containsAllEntriesOf(Map.of(
                "campaign_id", f.campaign(), "creator_id", f.creator(), "brand_id", f.brand(),
                "offer_id", f.offer(), "branch_id", secondBranch, "qr_token", secondToken));
        assertCampaignTotals(f, 2, 16000, 4000);
        assertBranchTotals(f, tuple(f.branch(), 1L, 10000L, 2500L),
                tuple(secondBranch, 1L, 6000L, 1500L));
        assertCampaignTotals(other, 1, 4000, 1000);
        assertBranchTotals(other, tuple(secondBranch, 1L, 4000L, 1000L));
    }

    @Test
    void rollsBackBothWritesIfTheTransactionFails() {
        var f = offer();
        String token = claim(f, "+12025550123");
        transactions.executeWithoutResult(transaction -> {
            redemptions.scan(f.brand(), f.branch(), token, 10000L);
            transaction.setRollbackOnly();
        });
        assertThat(count(f)).isZero();
        assertNoRedemptionTotals(f);
        assertThat(claims.get(token).status()).isEqualTo(ClaimResponse.Status.UNUSED);
    }

    @Test
    void rejectedScansPreserveCampaignTotalsAndTheOriginalRedemption() {
        var f = offer();
        String token = claim(f, "+12025550123");
        var result = redemptions.scan(f.brand(), f.branch(), token, 102L);
        assertThat(result.discountCents()).isEqualTo(26);
        assertThat(result.finalCents()).isEqualTo(76);
        assertCampaignTotals(f, 1, 102, 26);
        assertBranchTotals(f, tuple(f.branch(), 1L, 102L, 26L));
        var originalBranchDetails = redemptionDetails.details(f.campaign()).branches();
        assertThat(originalBranchDetails).extracting(BranchTotal::branchId, BranchTotal::redemptions,
                BranchTotal::revenueCents, BranchTotal::discountCents)
                .containsExactly(tuple(f.branch(), 1L, 102L, 26L));
        String unused = claim(f, "+12025550124");
        jdbc.update("UPDATE offer SET min_purchase_cents = 3000, all_branches = false WHERE id = ?", f.offer());
        jdbc.update("INSERT INTO offer_branch (offer_id, branch_id) VALUES (?, ?)", f.offer(), f.branch());
        reject(f, f.branch(), unused, 2000L, Reason.BELOW_MINIMUM, 1);
        reject(f, f.branch(), "z".repeat(43), 4000L, Reason.INVALID_TOKEN, 1);
        reject(f, branch(f.brand()), unused, 4000L, Reason.WRONG_BRANCH, 1);
        reject(f, f.branch(), token, 999L, Reason.ALREADY_USED, 1);
        assertCampaignTotals(f, 1, 102, 26);
        assertBranchTotals(f, tuple(f.branch(), 1L, 102L, 26L));
        assertThat(redemptionDetails.details(f.campaign()).branches()).isEqualTo(originalBranchDetails);
        assertThat(jdbc.queryForMap("SELECT bill_cents, discount_cents FROM redemption WHERE id = ?",
                result.redemptionId())).containsAllEntriesOf(Map.of("bill_cents", 102L, "discount_cents", 26L));
    }

    @Test
    void rejectsAnOfferAtTheExpiryBoundary() {
        var f = offer();
        String token = claim(f, "+12025550123");
        assertNoRedemptionTotals(f);
        jdbc.update("UPDATE offer SET expires_at = ? WHERE id = ?", Timestamp.from(NOW), f.offer());
        reject(f, f.branch(), token, 10000L, Reason.OFFER_EXPIRED, 0);
        assertNoRedemptionTotals(f);
    }

    @Test
    void checksBothBranchOwnershipAndOfferCoverage() {
        var f = offer();
        String token = claim(f, "+12025550123");
        jdbc.update("UPDATE offer SET all_branches = false WHERE id = ?", f.offer());
        jdbc.update("INSERT INTO offer_branch (offer_id, branch_id) VALUES (?, ?)", f.offer(), f.branch());
        reject(f, branch(f.brand()), token, 10000L, Reason.WRONG_BRANCH, 0);

        long otherBrand = brand();
        long otherBranch = branch(otherBrand);
        reject(f, otherBranch, token, 10000L, Reason.WRONG_BRANCH, 0);
        assertThat(jdbc.queryForObject("SELECT branch_id FROM scan_failure WHERE brand_id = ? ORDER BY id DESC LIMIT 1",
                Long.class, f.brand())).isNull();
        var other = new Fixture(otherBrand, otherBranch, f.creator(), f.campaign(), f.offer());
        reject(other, otherBranch, token, 10000L, Reason.INVALID_TOKEN, 0);
        assertThat(redemptions.scan(f.brand(), f.branch(), token, 10000L).discountCents()).isEqualTo(2500);
    }

    @Test
    void anotherBrandsValidTokenIsRejectedExactlyLikeAnUnknownToken() throws Exception {
        var owner = offer();
        String token = claim(owner, "+12025550123");
        long otherBrand = brand();
        long otherBranch = branch(otherBrand);
        String unknown = "z".repeat(43);
        assertNoRedemptionTotals(owner);

        String unknownBody = scanBody(otherBrand, otherBranch, unknown);
        String foreignBody = scanBody(otherBrand, otherBranch, token);
        assertThat(foreignBody).isEqualTo(unknownBody);

        var failures = jdbc.queryForList("""
                SELECT branch_id, bill_cents, qr_token, reason FROM scan_failure WHERE brand_id = ? ORDER BY id
                """, otherBrand);
        assertThat(failures).hasSize(2);
        var unknownRow = failures.get(0);
        var foreignRow = failures.get(1);
        assertThat(foreignRow).containsEntry("reason", "INVALID_TOKEN")
                .containsEntry("branch_id", unknownRow.get("branch_id"))
                .containsEntry("bill_cents", unknownRow.get("bill_cents"))
                .doesNotContainEntry("qr_token", token);
        assertThat(foreignRow.get("qr_token")).isNotEqualTo(unknownRow.get("qr_token")); // fingerprints differ per token
        assertThat(String.valueOf(foreignRow.get("qr_token"))).hasSameSizeAs(String.valueOf(unknownRow.get("qr_token")));
        assertThat(count(owner)).isZero();
        assertNoRedemptionTotals(owner);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM redemption WHERE brand_id = ?", Long.class, otherBrand))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM offer_claim WHERE qr_token = ?", String.class, token))
                .isEqualTo("UNUSED");
    }

    private String scanBody(long brand, long branch, String token) throws Exception {
        return mvc.perform(post(URL).with(csrf()).with(user(brandUser(brand)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"qrToken":"%s","branchId":%d,"billCents":10000}
                                """.formatted(token, branch)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.reason").value("INVALID_TOKEN"))
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    void rejectsABillBelowTheMinimumOrWithoutAPositiveAmount() throws Exception {
        var f = offer();
        String token = claim(f, "+12025550123");
        jdbc.update("UPDATE offer SET min_purchase_cents = 3000 WHERE id = ?", f.offer());
        reject(f, f.branch(), token, 2000L, Reason.BELOW_MINIMUM, 0);
        reject(f, f.branch(), token, 0L, Reason.INVALID_BILL, 0);
        for (String invalid : new String[]{"", ",\"billCents\":2000.5", ",\"billCents\":\"3000\"",
                ",\"billCents\":9223372036854775808"}) {
            mvc.perform(post(URL).with(csrf()).with(user(brandUser(f.brand())))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"qrToken":"%s","branchId":%d%s}
                                    """.formatted(token, f.branch(), invalid)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.reason").value("INVALID_BILL"));
        }
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM scan_failure
                WHERE brand_id = ? AND reason = 'INVALID_BILL' AND bill_cents IS NULL
                """, Long.class, f.brand())).isEqualTo(5);
        assertThat(count(f)).isZero();
    }

    @Test
    void rejectsMalformedAndUnknownTokensAndDisallowsInactiveAccounts() throws Exception {
        var f = offer();
        reject(f, f.branch(), "malformed", 10000L, Reason.INVALID_TOKEN, 0);
        reject(f, f.branch(), "z".repeat(43), 10000L, Reason.INVALID_TOKEN, 0);
        String token = claim(f, "+12025550123");
        String body = """
                {"qrToken":"%s","branchId":%d,"billCents":10000}
                """.formatted(token, f.branch());
        var postScan = post(URL).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body);
        mvc.perform(postScan).andExpect(status().isUnauthorized());
        mvc.perform(post(URL).with(csrf()).with(user(new CurrentUser(f.creator(), "creator@example.com",
                Role.CREATOR, false))).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE app_user SET status = 'SUSPENDED' WHERE id = ?", f.brand());
        mvc.perform(post(URL).with(csrf()).with(user(brandUser(f.brand())))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        assertThat(count(f)).isZero();
    }

    @Test
    void checksBeirutDayAndExclusiveEndTimeAndNonLiveCampaign() {
        var f = offer();
        String token = claim(f, "+12025550123");
        jdbc.update("UPDATE offer SET valid_days = 2 WHERE id = ?", f.offer());
        reject(f, f.branch(), token, 10000L, Reason.OUTSIDE_VALID_TIME, 0);
        jdbc.update("""
                UPDATE offer SET valid_days = 1, valid_from = time '11:30', valid_to = time '12:00' WHERE id = ?
                """, f.offer());
        reject(f, f.branch(), token, 10000L, Reason.OUTSIDE_VALID_TIME, 0);
        jdbc.update("UPDATE offer SET valid_from = time '12:00', valid_to = time '13:00' WHERE id = ?", f.offer());
        jdbc.update("UPDATE offer_campaign_status SET status = 'DRAFT' WHERE campaign_id = ?", f.campaign());
        reject(f, f.branch(), token, 10000L, Reason.OFFER_NOT_LIVE, 0);
        jdbc.update("UPDATE offer_campaign_status SET status = 'AWAITING_CREATOR_RECONFIRMATION' WHERE campaign_id = ?",
                f.campaign());
        reject(f, f.branch(), token, 10000L, Reason.OFFER_NOT_LIVE, 0);
        jdbc.update("UPDATE offer_campaign_status SET status = 'ACTIVE' WHERE campaign_id = ?", f.campaign());
        assertThat(redemptions.scan(f.brand(), f.branch(), token, 10000L).discountCents()).isEqualTo(2500);
    }

    @Test
    void respectsTheDinersPreviousRedemptions() {
        var f = offer();
        jdbc.update("UPDATE offer SET per_person_limit = 2 WHERE id = ?", f.offer());
        String first = claim(f, "+12025550123");
        redemptions.scan(f.brand(), f.branch(), first, 10000L);
        String next = claim(f, "+12025550123");
        jdbc.update("UPDATE offer SET per_person_limit = 1 WHERE id = ?", f.offer());
        reject(f, f.branch(), next, 10000L, Reason.PERSON_LIMIT_REACHED, 1);
        assertThat(jdbc.queryForObject("SELECT status FROM offer_claim WHERE qr_token = ?", String.class, next))
                .isEqualTo("UNUSED");
    }

    @Test
    void codeCheckLogsOnlyRejectedCodesAndNeverRedeems() throws Exception {
        var f = offer();
        String token = claim(f, "+12025550123");
        mvc.perform(post(URL + "/check").with(csrf()).with(user(brandUser(f.brand())))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"branchId":%d,"qrToken":"%s"}
                                """.formatted(f.branch(), token)))
                .andExpect(status().isNoContent());
        for (String value : List.of("null", "\"https://example.test/private?value=secret\"", "\"" + "z".repeat(43) + "\"")) {
            mvc.perform(post(URL + "/check").with(csrf()).with(user(brandUser(f.brand())))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"branchId":%d,"qrToken":%s}
                                    """.formatted(f.branch(), value)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.reason").value("INVALID_TOKEN"));
        }
        var failures = jdbc.queryForList("""
                SELECT branch_id, bill_cents, qr_token, reason FROM scan_failure WHERE brand_id = ? ORDER BY id
                """, f.brand());
        assertThat(failures).hasSize(3).allSatisfy(row -> assertThat(row)
                .containsEntry("branch_id", f.branch()).containsEntry("bill_cents", null)
                .containsEntry("reason", "INVALID_TOKEN"));
        assertThat(failures.get(0)).containsEntry("qr_token", "");
        assertThat(failures.get(1)).containsEntry("qr_token", "");
        assertThat((String) failures.get(2).get("qr_token")).matches("[a-f0-9]{64}");
        assertThat(count(f)).isZero();
        assertThat(claims.get(token).status()).isEqualTo(ClaimResponse.Status.UNUSED);
    }

    @Test
    void waitingRedemptionObservesCommittedCampaignRemoval() throws Exception {
        var f = offer();
        String token = claim(f, "+12025550123");
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = transactions.execute(transaction -> {
                campaigns.apply(f.campaign(), f.brand(), f.creator(), "REMOVED", 2, NOW);
                var attempt = worker.submit(() -> scanOutcome(f, token));
                await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE wait_event_type = 'Lock'
                            AND query ILIKE '%from offer_campaign_status%')
                        """, Boolean.class));
                return attempt;
            });
            assertThat(pending.get(10, TimeUnit.SECONDS)).isEqualTo(Reason.OFFER_NOT_LIVE);
        }
        assertThat(count(f)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM offer_claim WHERE qr_token = ?", String.class, token))
                .isEqualTo("UNUSED");
        assertThat(jdbc.queryForList("SELECT reason FROM scan_failure WHERE brand_id = ?", String.class, f.brand()))
                .containsExactly("OFFER_NOT_LIVE");
    }

    @Test
    void concurrentDuplicateScansRegisterTheDinersFinalRedemptionOnlyOnce() throws Exception {
        var f = offer();
        jdbc.update("UPDATE offer SET per_person_limit = 2 WHERE id = ?", f.offer());
        redemptions.scan(f.brand(), f.branch(), claim(f, "+12025550123"), 10000L);
        String token = claim(f, "+12025550123");
        race(f, token, token, Reason.ALREADY_USED, 2);
    }

    @Test
    void concurrentDifferentClaimsCannotBothTakeTheFinalSlot() throws Exception {
        var f = offer();
        jdbc.update("UPDATE offer SET max_redemptions = 1 WHERE id = ?", f.offer());
        race(f, claim(f, "+12025550123"), claim(f, "+12025550124"), Reason.OFFER_FULL, 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offer_claim WHERE offer_id = ? AND status = 'UNUSED'",
                Long.class, f.offer())).isEqualTo(1);
    }

    private void race(Fixture f, String first, String second, Reason rejected, long expectedCount) throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var attempts = transactions.execute(transaction -> {
                jdbc.queryForObject("SELECT campaign_id FROM offer_campaign_status WHERE campaign_id = ? FOR UPDATE",
                        Long.class, f.campaign());
                var left = pool.submit(() -> scanOutcome(f, first));
                var right = pool.submit(() -> scanOutcome(f, second));
                await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject("""
                        SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'
                            AND query ILIKE '%from offer_campaign_status%'
                        """, Long.class) >= 2);
                return List.of(left, right);
            });
            Reason left = attempts.get(0).get(10, TimeUnit.SECONDS);
            Reason right = attempts.get(1).get(10, TimeUnit.SECONDS);
            assertThat(Arrays.asList(left, right)).containsExactlyInAnyOrder(null, rejected);
        }
        assertThat(count(f)).isEqualTo(expectedCount);
        assertCampaignTotals(f, expectedCount, expectedCount * 10000, expectedCount * 2500);
        assertBranchTotals(f, tuple(f.branch(), expectedCount, expectedCount * 10000, expectedCount * 2500));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scan_failure WHERE brand_id = ? AND reason = ?",
                Long.class, f.brand(), rejected.name())).isEqualTo(1);
    }

    private Reason scanOutcome(Fixture f, String token) {
        try {
            redemptions.scan(f.brand(), f.branch(), token, 10000L);
            return null;
        } catch (ScanRejectedException rejection) {
            return rejection.reason();
        }
    }

    private void reject(Fixture f, long branch, String token, Long bill, Reason reason, long expectedCount) {
        assertThatThrownBy(() -> redemptions.scan(f.brand(), branch, token, bill))
                .isInstanceOfSatisfying(ScanRejectedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
        var failure = jdbc.queryForMap("""
                SELECT reason, qr_token FROM scan_failure WHERE brand_id = ? ORDER BY id DESC LIMIT 1
                """, f.brand());
        assertThat(failure).containsEntry("reason", reason.name()).doesNotContainEntry("qr_token", token);
        assertThat(count(f)).isEqualTo(expectedCount);
    }

    private long count(Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM redemption WHERE offer_id = ?", Long.class, f.offer());
    }

    private void assertCampaignTotals(Fixture fixture, long count, long revenue, long discount) {
        assertThat(redemptionRows.totalsByCampaign(List.of(fixture.campaign()))).singleElement().satisfies(totals -> {
            assertThat(totals.getCampaignId()).isEqualTo(fixture.campaign());
            assertThat(totals.getRedemptions()).isEqualTo(count);
            assertThat(totals.getRevenueCents()).isEqualTo(revenue);
            assertThat(totals.getDiscountCents()).isEqualTo(discount);
        });
    }

    private void assertNoRedemptionTotals(Fixture fixture) {
        assertThat(redemptionRows.totalsByCampaign(List.of(fixture.campaign()))).isEmpty();
        assertThat(redemptionRows.totalsByBranch(fixture.campaign())).isEmpty();
    }

    private void assertBranchTotals(Fixture fixture, Tuple... expected) {
        var branches = redemptionRows.totalsByBranch(fixture.campaign());
        assertThat(branches).extracting(BranchTotals::getBranchId, BranchTotals::getRedemptions,
                BranchTotals::getRevenueCents, BranchTotals::getDiscountCents).containsExactlyInAnyOrder(expected);
        long branchCount = branches.stream().mapToLong(BranchTotals::getRedemptions).sum();
        assertThat(redemptionRows.totalsByCampaign(List.of(fixture.campaign())))
                .singleElement().satisfies(campaign -> assertThat(campaign.getRedemptions()).isEqualTo(branchCount));
    }

    private String claim(Fixture f, String phone) {
        return claims.claim(f.offer(), new ClaimRequest(phone, true)).qrToken();
    }

    private Fixture offer() {
        long brand = brand();
        return offer(brand, branch(brand));
    }

    private Fixture offer(long brand, long branch) {
        long creator = account("CREATOR");
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents, verification_status, storefront_slug)
                VALUES (?, 'Creator', 'Burgers', 'Beirut', 1000, 5000, 'APPROVED', ?)
                """, creator, "redemption-test-" + creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, start_date, last_posting_date)
                VALUES (?, ?, 'Redemption test', 'ACTIVE', 25000, date '2030-01-07', date '2030-01-14') RETURNING id
                """, Long.class, brand, creator);
        jdbc.update("""
                INSERT INTO offer_campaign_status (campaign_id, brand_id, creator_id, status, campaign_version, changed_at)
                VALUES (?, ?, ?, 'ACTIVE', 1, now())
                """, campaign, brand, creator);
        long offer = jdbc.queryForObject("""
                INSERT INTO offer (campaign_id, discount_percent, expires_at)
                VALUES (?, 25, timestamptz '2030-01-14 22:00:00Z') RETURNING id
                """, Long.class, campaign);
        return new Fixture(brand, branch, creator, campaign, offer);
    }

    private long brand() {
        long brand = account("BRAND");
        jdbc.update("""
                INSERT INTO brand (user_id, business_name, contact_person, phone)
                VALUES (?, 'Diner Burgers', 'Contact', '+12025550123')
                """, brand);
        return brand;
    }

    private long branch(long brand) {
        return jdbc.queryForObject("INSERT INTO branch (brand_id, name, location) VALUES (?, 'Main', 'Beirut') RETURNING id",
                Long.class, brand);
    }

    private long account(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role, status)
                VALUES (?, 'hash', ?, 'ACTIVE') RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private static CurrentUser brandUser(long id) {
        return new CurrentUser(id, "cashier@example.com", Role.BRAND, false);
    }

    private record Fixture(long brand, long branch, long creator, long campaign, long offer) {
    }
}
