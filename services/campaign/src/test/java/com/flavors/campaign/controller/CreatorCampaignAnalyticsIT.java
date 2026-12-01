package com.flavors.campaign.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.contracts.internal.v1.InternalCreatorsV1;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CreatorCampaignAnalyticsIT {

    private static final String PATH = "/api/creator/campaigns";
    private static final String KEY = "test-internal-key";
    private static final String ENGAGEMENT = """
            {"views":1200,"likes":96,"comments":14,"shares":8}
            """;
    private static final AtomicReference<String> REDEMPTIONS = new AtomicReference<>();
    private static final AtomicInteger OFFER_REQUESTS = new AtomicInteger();
    private static HttpServer server;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private long creator;
    private long brand;

    @DynamicPropertySource
    static void internalApis(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/creators/v1/", exchange -> respond(exchange, ENGAGEMENT));
        server.createContext("/internal/offers/v1/campaigns/", exchange -> {
            OFFER_REQUESTS.incrementAndGet();
            respond(exchange, REDEMPTIONS.get());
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
        REDEMPTIONS.set("{\"redemptions\":5,\"revenueCents\":50000,\"discountCents\":10000}");
        OFFER_REQUESTS.set(0);
        creator = newCreator();
        brand = newUser(Role.BRAND);
        jdbc.update("""
                INSERT INTO brand (user_id, business_name, contact_person, phone)
                VALUES (?, 'Burgers', 'Contact', '5551234')
                """, brand);
    }

    @Test
    void activeCampaignHasTheSharedRoiAndOnlyCreatorSafeFields() throws Exception {
        long campaign = campaign(creator, CampaignStatus.ACTIVE);
        analytics(campaign).andExpect(status().isOk()).andExpect(content().json("""
                {"status":"ACTIVE","engagement":%s,
                 "results":{"redemptions":5,"revenueCents":50000,"roiPercent":66.7,"refunded":false}}
                """.formatted(ENGAGEMENT), JsonCompareMode.STRICT));

        REDEMPTIONS.set("{\"redemptions\":6,\"revenueCents\":60000,\"discountCents\":12000}");
        analytics(campaign).andExpect(status().isOk())
                .andExpect(jsonPath("$.results.redemptions").value(6))
                .andExpect(jsonPath("$.results.roiPercent").value(87.5));
    }

    @Test
    void disputedCampaignShowsResultsSoFar() throws Exception {
        analytics(campaign(creator, CampaignStatus.DISPUTED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISPUTED"))
                .andExpect(jsonPath("$.results.redemptions").value(5))
                .andExpect(jsonPath("$.engagement.views").value(1200));
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class, names = {"CANCELLED", "REJECTED", "DECLINED"})
    void cancelledOrRejectedCampaignShowsOnlyEngagement(CampaignStatus campaignStatus) throws Exception {
        analytics(campaign(creator, campaignStatus)).andExpect(status().isOk()).andExpect(content().json("""
                {"status":"%s","engagement":%s}
                """.formatted(campaignStatus, ENGAGEMENT), JsonCompareMode.STRICT));
        assertThat(OFFER_REQUESTS.get()).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class, names = {"ACTIVE", "COMPLETED"})
    void noRedemptionMeansZeroRevenueAndNoRoiEvenWithAnAgreedPrice(CampaignStatus campaignStatus)
            throws Exception {
        REDEMPTIONS.set("{\"redemptions\":0,\"revenueCents\":0,\"discountCents\":0}");
        analytics(campaign(creator, campaignStatus)).andExpect(status().isOk())
                .andExpect(content().json("""
                        {"status":"%s","engagement":%s,
                         "results":{"redemptions":0,"revenueCents":0,"roiPercent":null,"refunded":false}}
                        """.formatted(campaignStatus, ENGAGEMENT), JsonCompareMode.STRICT));
    }

    @Test
    void refundedCampaignHasNoRoiAndIsFlaggedRefunded() throws Exception {
        long campaign = campaign(creator, CampaignStatus.COMPLETED);
        jdbc.update("UPDATE campaign SET money_outcome = 'REFUNDED' WHERE id = ?", campaign);
        analytics(campaign).andExpect(status().isOk()).andExpect(content().json("""
                {"status":"COMPLETED","engagement":%s,
                 "results":{"redemptions":5,"revenueCents":50000,"roiPercent":null,"refunded":true}}
                """.formatted(ENGAGEMENT), JsonCompareMode.STRICT));
    }

    @Test
    void splitCampaignUsesTheCostAdjustedByTheDisputeRefund() throws Exception {
        long campaign = campaign(creator, CampaignStatus.COMPLETED);
        jdbc.update("UPDATE campaign SET money_outcome = 'SPLIT' WHERE id = ?", campaign);
        jdbc.update("""
                INSERT INTO dispute (campaign_id, origin, evidence_deadline, status, creator_share_percent, decided_by,
                    decided_at) VALUES (?, 'REJECTION', now(), 'DECIDED', 70, ?, now())
                """, campaign, brand);
        // Agreed 20 000, creator share 70 % so 6 000 refunded: cost (20 000 - 6 000) + 10 000 = 24 000,
        // ROI (50 000 - 24 000) / 24 000 = 108.3 %.
        analytics(campaign).andExpect(status().isOk())
                .andExpect(jsonPath("$.results.roiPercent").value(108.3))
                .andExpect(jsonPath("$.results.refunded").value(false));
    }

    @Test
    void onlyTheCampaignsCreatorCanSeeItsAnalyticsAndBrandDraftsStayPrivate() throws Exception {
        long rejected = campaign(creator, CampaignStatus.REJECTED);
        long cancelled = campaign(creator, CampaignStatus.CANCELLED);
        long disputed = campaign(creator, CampaignStatus.DISPUTED);
        long draft = campaign(creator, CampaignStatus.DRAFT);
        long otherCreator = newCreator();
        long someoneElsesActive = campaign(otherCreator, CampaignStatus.ACTIVE);
        long someoneElsesCompleted = campaign(otherCreator, CampaignStatus.COMPLETED);

        mvc.perform(get(PATH + "/analytics").with(user(principal(creator, Role.CREATOR))))
                .andExpect(status().isOk()).andExpect(content().json("""
                        [{"id":%d,"name":"Campaign","status":"DISPUTED"},
                         {"id":%d,"name":"Campaign","status":"CANCELLED"},
                         {"id":%d,"name":"Campaign","status":"REJECTED"}]
                        """.formatted(disputed, cancelled, rejected), JsonCompareMode.STRICT));
        analytics(draft).andExpect(status().isNotFound());
        analytics(someoneElsesActive).andExpect(status().isNotFound());
        analytics(someoneElsesCompleted).andExpect(status().isNotFound());
        mvc.perform(get(PATH + "/{id}/analytics", disputed).with(user(principal(brand, Role.BRAND))))
                .andExpect(status().isForbidden());
        assertThat(OFFER_REQUESTS.get()).isZero();
    }

    @Test
    void unauthenticatedRequestsCannotListOrReadCompletedCampaigns() throws Exception {
        long completed = campaign(creator, CampaignStatus.COMPLETED);
        mvc.perform(get(PATH + "/analytics")).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH + "/{id}/analytics", completed)).andExpect(status().isUnauthorized());
        assertThat(OFFER_REQUESTS.get()).isZero();
    }

    @Test
    void downstreamFailureDoesNotLookLikeZeroRedemptions() throws Exception {
        REDEMPTIONS.set(null);
        analytics(campaign(creator, CampaignStatus.ACTIVE)).andExpect(status().isServiceUnavailable());
    }

    private static void respond(HttpExchange exchange, String json) throws IOException {
        try (exchange) {
            if (!KEY.equals(exchange.getRequestHeaders().getFirst(InternalCreatorsV1.KEY_HEADER))) {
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
        return mvc.perform(get(PATH + "/{id}/analytics", campaign).with(user(principal(creator, Role.CREATOR))));
    }

    private static CurrentUser principal(long id, Role role) {
        return new CurrentUser(id, "user@example.com", role, "unused", true);
    }

    private long newCreator() {
        long id = newUser(Role.CREATOR);
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents) VALUES (?, 'Creator', 'Food', 'Beirut', 1000, 5000)
                """, id);
        return id;
    }

    private long newUser(Role role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, 'unused', ?) RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role.name());
    }

    private long campaign(long creatorId, CampaignStatus campaignStatus) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date)
                VALUES (?, ?, 'Campaign', ?, 20000, 20000, current_date, current_date + 7) RETURNING id
                """, Long.class, brand, creatorId, campaignStatus.name());
    }
}
