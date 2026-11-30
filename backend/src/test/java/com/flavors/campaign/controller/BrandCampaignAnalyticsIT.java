package com.flavors.campaign.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.dto.CurrentUser;
import com.flavors.enums.Role;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** UC-F13.1 (EEC-51): the brand's campaign performance and ROI, with the offer and creator services faked over HTTP. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class BrandCampaignAnalyticsIT {

    private static final String PATH = "/api/brand/campaigns";
    private static final String KEY = "test-internal-key";
    private static final String ENGAGEMENT = """
            {"views":1200,"likes":300,"comments":40,"shares":12}
            """;
    // TC-F13.1.1: five $100 bills with a 20% offer, three at Hamra and two at Verdun.
    private static final String TC_TOTALS = """
            {"redemptions":5,"revenueCents":50000,"discountCents":10000}
            """;
    private static final String TC_DETAILS = """
            {"qrCodesIssued":12,
             "branches":[{"branchId":11,"branchName":"Hamra","redemptions":3,"revenueCents":30000,
                          "discountCents":6000},
                         {"branchId":12,"branchName":"Verdun","redemptions":2,"revenueCents":20000,
                          "discountCents":4000}],
             "recent":[{"redeemedAt":"2030-01-02T08:00:00Z","branchId":11,"branchName":"Hamra","billCents":10000,
                        "discountCents":2000,"maskedPhone":"+961 *****56"},
                       {"redeemedAt":"2030-01-02T07:30:00Z","branchId":12,"branchName":"Verdun","billCents":10000,
                        "discountCents":2000,"maskedPhone":"+1 ********23"}]}
            """;
    private static final AtomicReference<String> TOTALS = new AtomicReference<>();
    private static final AtomicReference<String> DETAILS = new AtomicReference<>();
    private static final AtomicReference<String> FRESHNESS = new AtomicReference<>();
    private static final AtomicInteger OFFER_REQUESTS = new AtomicInteger();
    private static HttpServer server;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private long brand;
    private long creator;

    @DynamicPropertySource
    static void internalApis(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/creators/v1/", exchange -> respond(exchange,
                exchange.getRequestURI().getPath().endsWith("/engagement-freshness") ? FRESHNESS.get() : ENGAGEMENT));
        server.createContext("/internal/offers/v1/campaigns/", exchange -> {
            OFFER_REQUESTS.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            respond(exchange, path.endsWith("/redemption-details") ? DETAILS.get()
                    : path.endsWith("/redemption-totals") ? TOTALS.get() : null);
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        registry.add("flavors.creator.base-url", () -> url);
        registry.add("flavors.offer.base-url", () -> url);
        registry.add("flavors.internal.key", () -> KEY);
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @BeforeEach
    void setUp() {
        TOTALS.set(TC_TOTALS);
        DETAILS.set(TC_DETAILS);
        FRESHNESS.set("{\"lastUpdatedAt\":\"2030-01-02T09:00:00Z\",\"accountConnected\":true}");
        OFFER_REQUESTS.set(0);
        brand = newBrand();
        creator = newCreator("Nour Haddad");
    }

    @Test
    void tcF1311ShowsRevenueCostRoiAndCostPerRedemptionPerCampaignAndPerBranch() throws Exception {
        long campaign = campaign(brand, creator, CampaignStatus.ACTIVE, 20_000L, "2030-01-02T10:00:00Z");

        analytics(campaign).andExpect(status().isOk()).andExpect(content().json("""
                {"campaignId":%d,"name":"Summer menu launch","status":"ACTIVE",
                 "creator":{"id":%d,"displayName":"Nour Haddad"},
                 "agreedPriceCents":20000,
                 "engagement":{"views":1200,"likes":300,"comments":40,"shares":12,
                               "lastUpdatedAt":"2030-01-02T09:00:00Z","accountConnected":true},
                 "results":{"redemptions":5,"revenueCents":50000,"discountCents":10000,"costCents":30000,
                            "costPerRedemptionCents":6000,"roiPercent":66.7,"qrCodesIssued":12,"refunded":false},
                 "branches":[{"branchId":11,"name":"Hamra","redemptions":3,"revenueCents":30000,"discountCents":6000,
                              "costCents":18000,"costPerRedemptionCents":6000,"roiPercent":66.7},
                             {"branchId":12,"name":"Verdun","redemptions":2,"revenueCents":20000,"discountCents":4000,
                              "costCents":12000,"costPerRedemptionCents":6000,"roiPercent":66.7}],
                 "recentRedemptions":[{"redeemedAt":"2030-01-02T08:00:00Z","branchName":"Hamra","billCents":10000,
                                       "discountCents":2000,"phone":"+961 *****56"},
                                      {"redeemedAt":"2030-01-02T07:30:00Z","branchName":"Verdun","billCents":10000,
                                       "discountCents":2000,"phone":"+1 ********23"}]}
                """.formatted(campaign, creator), JsonCompareMode.STRICT));

        // FR-F13.5: nothing is cached, so the next refresh shows a new redemption.
        TOTALS.set("{\"redemptions\":6,\"revenueCents\":60000,\"discountCents\":12000}");
        analytics(campaign).andExpect(status().isOk())
                .andExpect(jsonPath("$.results.redemptions").value(6))
                .andExpect(jsonPath("$.results.costCents").value(32000))
                .andExpect(jsonPath("$.results.costPerRedemptionCents").value(5333))
                .andExpect(jsonPath("$.results.roiPercent").value(87.5));
    }

    @Test
    void theCreatorsPriceIsSplitAcrossBranchesByTheirRedemptions() throws Exception {
        TOTALS.set("{\"redemptions\":3,\"revenueCents\":17000,\"discountCents\":3400}");
        DETAILS.set("""
                {"qrCodesIssued":3,
                 "branches":[{"branchId":11,"branchName":"Hamra","redemptions":1,"revenueCents":5000,
                              "discountCents":1000},
                             {"branchId":12,"branchName":"Verdun","redemptions":2,"revenueCents":12000,
                              "discountCents":2400}],
                 "recent":[]}
                """);
        long campaign = campaign(brand, creator, CampaignStatus.PROOF_SUBMITTED, 10_000L, "2030-01-02T10:00:00Z");

        // Hamra carries 1/3 of the price (3 333) and Verdun 2/3 (6 667), each plus its own discounts.
        analytics(campaign).andExpect(status().isOk())
                .andExpect(jsonPath("$.results.costCents").value(13400))
                .andExpect(jsonPath("$.results.costPerRedemptionCents").value(4467))
                .andExpect(jsonPath("$.results.roiPercent").value(26.9))
                .andExpect(content().json("""
                        {"branches":[{"branchId":11,"name":"Hamra","redemptions":1,"revenueCents":5000,
                                      "discountCents":1000,"costCents":4333,"costPerRedemptionCents":4333,
                                      "roiPercent":15.4},
                                     {"branchId":12,"name":"Verdun","redemptions":2,"revenueCents":12000,
                                      "discountCents":2400,"costCents":9067,"costPerRedemptionCents":4534,
                                      "roiPercent":32.3}],
                         "recentRedemptions":[]}
                        """, JsonCompareMode.LENIENT));
    }

    // Review of EEC-51: a full refund leaves only the discounts as cost and no ROI, like the creator's view.
    @Test
    void aFullyRefundedCampaignHasNoRoiAndIsFlaggedRefunded() throws Exception {
        long campaign = campaign(brand, creator, CampaignStatus.CANCELLED, 20_000L, "2030-01-02T10:00:00Z");
        jdbc.update("UPDATE campaign SET money_outcome = 'REFUNDED' WHERE id = ?", campaign);

        analytics(campaign).andExpect(status().isOk()).andExpect(content().json("""
                {"results":{"redemptions":5,"revenueCents":50000,"discountCents":10000,"costCents":10000,
                            "costPerRedemptionCents":2000,"roiPercent":null,"qrCodesIssued":12,"refunded":true},
                 "branches":[{"branchId":11,"costCents":6000,"costPerRedemptionCents":2000,"roiPercent":null},
                             {"branchId":12,"costCents":4000,"costPerRedemptionCents":2000,"roiPercent":null}]}
                """, JsonCompareMode.LENIENT));
    }

    // Review of EEC-51: a dispute split refunds part of the price, so the cost is (agreed - refunded) + discounts.
    @Test
    void aDisputeSplitUsesTheAdjustedCostForTheCampaignAndEachBranch() throws Exception {
        long campaign = campaign(brand, creator, CampaignStatus.COMPLETED, 20_000L, "2030-01-02T10:00:00Z");
        jdbc.update("UPDATE campaign SET money_outcome = 'SPLIT' WHERE id = ?", campaign);
        dispute(campaign, true);

        // Creator share 60 %, so 8 000 was refunded and 12 000 paid: cost 12 000 + 10 000 = 22 000,
        // ROI (50 000 - 22 000) / 22 000 = 127.3 %. Hamra carries 3/5 of the 12 000 paid, Verdun 2/5.
        analytics(campaign).andExpect(status().isOk()).andExpect(content().json("""
                {"results":{"costCents":22000,"costPerRedemptionCents":4400,"roiPercent":127.3,"refunded":false},
                 "branches":[{"branchId":11,"costCents":13200,"costPerRedemptionCents":4400,"roiPercent":127.3},
                             {"branchId":12,"costCents":8800,"costPerRedemptionCents":4400,"roiPercent":127.3}]}
                """, JsonCompareMode.LENIENT));
    }

    // A frozen campaign has no money outcome yet: it keeps its normal cost until the dispute is settled.
    @Test
    void aFrozenCampaignKeepsItsNormalCostUntilTheDisputeIsSettled() throws Exception {
        long campaign = campaign(brand, creator, CampaignStatus.DISPUTED, 20_000L, "2030-01-02T10:00:00Z");
        dispute(campaign, false);

        analytics(campaign).andExpect(status().isOk())
                .andExpect(jsonPath("$.results.costCents").value(30000))
                .andExpect(jsonPath("$.results.roiPercent").value(66.7))
                .andExpect(jsonPath("$.results.refunded").value(false));
    }

    @Test
    void noRedemptionMeansZerosAndNoCostPerRedemptionOrRoi() throws Exception {
        TOTALS.set("{\"redemptions\":0,\"revenueCents\":0,\"discountCents\":0}");
        DETAILS.set("{\"qrCodesIssued\":4,\"branches\":[],\"recent\":[]}");
        long campaign = campaign(brand, creator, CampaignStatus.ACTIVE, 20_000L, "2030-01-02T10:00:00Z");

        analytics(campaign).andExpect(status().isOk()).andExpect(content().json("""
                {"results":{"redemptions":0,"revenueCents":0,"discountCents":0,"costCents":20000,
                            "costPerRedemptionCents":null,"roiPercent":null,"qrCodesIssued":4},
                 "branches":[],"recentRedemptions":[]}
                """, JsonCompareMode.LENIENT));
    }

    @Test
    void aPriceNotAgreedYetCountsAsZero() throws Exception {
        TOTALS.set("{\"redemptions\":0,\"revenueCents\":0,\"discountCents\":0}");
        DETAILS.set("{\"qrCodesIssued\":0,\"branches\":[],\"recent\":[]}");
        long campaign = campaign(brand, creator, CampaignStatus.AWAITING_CREATOR_RESPONSE, null,
                "2030-01-02T10:00:00Z");

        analytics(campaign).andExpect(status().isOk()).andExpect(content().json("""
                {"status":"AWAITING_CREATOR_RESPONSE","agreedPriceCents":null,
                 "results":{"redemptions":0,"revenueCents":0,"discountCents":0,"costCents":0,
                            "costPerRedemptionCents":null,"roiPercent":null,"qrCodesIssued":0}}
                """, JsonCompareMode.LENIENT));
    }

    @Test
    void aDisconnectedCreatorKeepsTheLastFiguresWithTheirTime() throws Exception {
        FRESHNESS.set("{\"lastUpdatedAt\":\"2030-01-01T06:00:00Z\",\"accountConnected\":false}");
        long campaign = campaign(brand, creator, CampaignStatus.ACTIVE, 20_000L, "2030-01-02T10:00:00Z");

        analytics(campaign).andExpect(status().isOk()).andExpect(content().json("""
                {"engagement":{"views":1200,"likes":300,"comments":40,"shares":12,
                               "lastUpdatedAt":"2030-01-01T06:00:00Z","accountConnected":false}}
                """, JsonCompareMode.LENIENT));
    }

    @Test
    void theListHasEveryCampaignButDraftsAndMarksThePastOnes() throws Exception {
        long active = campaign(brand, creator, CampaignStatus.ACTIVE, 20_000L, "2030-01-09T10:00:00Z");
        long openDispute = campaign(brand, creator, CampaignStatus.DISPUTED, 20_000L, "2030-01-08T10:00:00Z");
        dispute(openDispute, false);
        cancellation(openDispute, "WORK_STARTED", "DISPUTE_OPENED");
        long decidedDispute = campaign(brand, creator, CampaignStatus.DISPUTED, 20_000L, "2030-01-07T10:00:00Z");
        dispute(decidedDispute, true);
        long completed = campaign(brand, creator, CampaignStatus.COMPLETED, 20_000L, "2030-01-06T10:00:00Z");
        long cancelled = campaign(brand, creator, CampaignStatus.CANCELLED, 20_000L, "2030-01-05T10:00:00Z");
        cancellation(cancelled, "BEFORE_WORK", "FULL_REFUND");
        long expired = campaign(brand, creator, CampaignStatus.EXPIRED, null, "2030-01-04T10:00:00Z");
        long removed = campaign(brand, creator, CampaignStatus.REMOVED, 20_000L, "2030-01-03T10:00:00Z");
        long waiting = campaign(brand, newCreator("Karim"), CampaignStatus.AWAITING_PAYMENT, 20_000L,
                "2030-01-02T10:00:00Z");
        campaign(brand, creator, CampaignStatus.DRAFT, null, "2030-01-10T10:00:00Z");
        campaign(newBrand(), creator, CampaignStatus.ACTIVE, 20_000L, "2030-01-10T10:00:00Z");

        mvc.perform(get(PATH + "/analytics").with(user(principal(brand, Role.BRAND))))
                .andExpect(status().isOk()).andExpect(content().json("""
                        [{"id":%d,"name":"Summer menu launch","status":"ACTIVE","creatorName":"Nour Haddad",
                          "past":false,"updatedAt":"2030-01-09T10:00:00Z"},
                         {"id":%d,"name":"Summer menu launch","status":"DISPUTED","creatorName":"Nour Haddad",
                          "past":false,"updatedAt":"2030-01-08T10:00:00Z"},
                         {"id":%d,"name":"Summer menu launch","status":"DISPUTED","creatorName":"Nour Haddad",
                          "past":true,"updatedAt":"2030-01-07T10:00:00Z"},
                         {"id":%d,"name":"Summer menu launch","status":"COMPLETED","creatorName":"Nour Haddad",
                          "past":true,"updatedAt":"2030-01-06T10:00:00Z"},
                         {"id":%d,"name":"Summer menu launch","status":"CANCELLED","creatorName":"Nour Haddad",
                          "past":true,"updatedAt":"2030-01-05T10:00:00Z"},
                         {"id":%d,"name":"Summer menu launch","status":"EXPIRED","creatorName":"Nour Haddad",
                          "past":true,"updatedAt":"2030-01-04T10:00:00Z"},
                         {"id":%d,"name":"Summer menu launch","status":"REMOVED","creatorName":"Nour Haddad",
                          "past":true,"updatedAt":"2030-01-03T10:00:00Z"},
                         {"id":%d,"name":"Summer menu launch","status":"AWAITING_PAYMENT","creatorName":"Karim",
                          "past":false,"updatedAt":"2030-01-02T10:00:00Z"}]
                        """.formatted(active, openDispute, decidedDispute, completed, cancelled, expired, removed,
                        waiting), JsonCompareMode.STRICT));
        assertThat(OFFER_REQUESTS.get()).isZero();
    }

    @Test
    void cancelledAndExpiredCampaignsStillShowTheirResults() throws Exception {
        long cancelled = campaign(brand, creator, CampaignStatus.CANCELLED, 20_000L, "2030-01-02T10:00:00Z");
        long expired = campaign(brand, creator, CampaignStatus.EXPIRED, null, "2030-01-02T10:00:00Z");

        analytics(cancelled).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.results.redemptions").value(5));
        analytics(expired).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.results.costCents").value(10000));
    }

    @Test
    void anotherBrandsCampaignAndDraftsAreNotFound() throws Exception {
        long someoneElses = campaign(newBrand(), creator, CampaignStatus.ACTIVE, 20_000L, "2030-01-02T10:00:00Z");
        long draft = campaign(brand, creator, CampaignStatus.DRAFT, null, "2030-01-02T10:00:00Z");

        analytics(someoneElses).andExpect(status().isNotFound());
        analytics(draft).andExpect(status().isNotFound());
        analytics(Long.MAX_VALUE).andExpect(status().isNotFound());
        assertThat(OFFER_REQUESTS.get()).isZero();
    }

    @Test
    void onlyABrandCanReadItsResults() throws Exception {
        long campaign = campaign(brand, creator, CampaignStatus.ACTIVE, 20_000L, "2030-01-02T10:00:00Z");

        mvc.perform(get(PATH + "/analytics")).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH + "/{id}/analytics", campaign)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH + "/analytics").with(user(principal(creator, Role.CREATOR))))
                .andExpect(status().isForbidden());
        mvc.perform(get(PATH + "/{id}/analytics", campaign).with(user(principal(creator, Role.CREATOR))))
                .andExpect(status().isForbidden());
        assertThat(OFFER_REQUESTS.get()).isZero();
    }

    @Test
    void anUnreachableServiceIsUnavailableNotZero() throws Exception {
        long campaign = campaign(brand, creator, CampaignStatus.ACTIVE, 20_000L, "2030-01-02T10:00:00Z");

        DETAILS.set(null);
        analytics(campaign).andExpect(status().isServiceUnavailable());
        DETAILS.set(TC_DETAILS);
        FRESHNESS.set(null);
        analytics(campaign).andExpect(status().isServiceUnavailable());
    }

    private static void respond(HttpExchange exchange, String json) throws IOException {
        try (exchange) {
            if (!KEY.equals(exchange.getRequestHeaders().getFirst(InternalOffersV1.KEY_HEADER))) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            if (json == null) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private ResultActions analytics(long campaign) throws Exception {
        return mvc.perform(get(PATH + "/{id}/analytics", campaign).with(user(principal(brand, Role.BRAND))));
    }

    private static CurrentUser principal(long id, Role role) {
        return new CurrentUser(id, "user@example.com", role, "unused", true);
    }

    private long newBrand() {
        long id = newUser(Role.BRAND);
        jdbc.update("""
                INSERT INTO brand (user_id, business_name, contact_person, phone)
                VALUES (?, 'Burgers', 'Contact', '5551234')
                """, id);
        return id;
    }

    private long newCreator(String displayName) {
        long id = newUser(Role.CREATOR);
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents) VALUES (?, ?, 'Food', 'Beirut', 1000, 5000)
                """, id, displayName);
        return id;
    }

    private long newUser(Role role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, 'unused', ?) RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role.name());
    }

    private long campaign(long brandId, long creatorId, CampaignStatus campaignStatus, Long agreedPrice,
                          String updatedAt) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date, removed_reason, updated_at)
                VALUES (?, ?, 'Summer menu launch', ?, 20000, ?, current_date, current_date + 7,
                    CASE WHEN ? = 'REMOVED' THEN 'Breaks the rules' END, CAST(? AS timestamptz))
                RETURNING id
                """, Long.class, brandId, creatorId, campaignStatus.name(), agreedPrice, campaignStatus.name(),
                updatedAt);
    }

    private void dispute(long campaign, boolean decided) {
        long admin = newUser(Role.ADMIN);
        jdbc.update("""
                INSERT INTO dispute (campaign_id, origin, evidence_deadline, status, creator_share_percent, decided_by,
                                     decided_at)
                VALUES (?, 'REJECTION', now() + interval '3 days', ?, ?, ?, CASE WHEN ? THEN now() END)
                """, campaign, decided ? "DECIDED" : "OPEN", decided ? 60 : null, decided ? admin : null, decided);
    }

    private void cancellation(long campaign, String stage, String outcome) {
        jdbc.update("INSERT INTO cancellation (campaign_id, cancelled_by, stage, outcome) "
                + "SELECT id, brand_id, ?, ? FROM campaign WHERE id = ?", stage, outcome, campaign);
    }
}
