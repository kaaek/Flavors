package com.flavors.payment.staging;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "flavors.whish.mode=demo")
@AutoConfigureMockMvc
@Import(PaymentStagingIT.Database.class)
class PaymentStagingIT {

    private static final String INTERNAL_KEY = "test-internal-key";
    private static HttpServer campaign;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean JwtDecoder decoder;

    @DynamicPropertySource
    static void configureCampaign(DynamicPropertyRegistry registry) throws IOException {
        campaign = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        campaign.start();
        registry.add("flavors.campaign.base-url", () -> "http://127.0.0.1:" + campaign.getAddress().getPort());
        registry.add("flavors.internal.key", () -> INTERNAL_KEY);
    }

    @AfterAll
    static void stopCampaign() {
        if (campaign != null) {
            campaign.stop(0);
        }
    }

    @Test
    void escrowReadsUseCampaignOwnershipAndTheMonolithSchema() throws Exception {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Brand', 'M', '1')", brand);
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, price_max_cents)
                VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0)
                """, creator);
        long id = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date)
                VALUES (?, ?, 'Read test', 'ACTIVE', 20003, 20003, current_date, current_date) RETURNING id
                """, Long.class, brand, creator);
        jdbc.update("""
                INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at)
                VALUES (?, ?, 20003, 'DEMO', 'HELD', now())
                """, id, creator);
        var campaignStatus = new AtomicReference<>("ACTIVE");
        stubCampaign(id, brand, creator, campaignStatus);

        allowToken("brand", brand, "BRAND");
        allowToken("creator", creator, "CREATOR");
        allowToken("stranger", brand + 10000, "BRAND");
        String brandPath = "/api/brand/campaigns/" + id + "/escrow";
        String creatorPath = "/api/creator/campaigns/" + id + "/escrow";
        mvc.perform(get(brandPath).header("Authorization", "Bearer brand"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.campaignId").value(id))
                .andExpect(jsonPath("$.status").value("HELD")).andExpect(jsonPath("$.amountCents").value(20003));
        mvc.perform(get(creatorPath).header("Authorization", "Bearer creator"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("HELD"))
                .andExpect(jsonPath("$.payoutStatus").isEmpty());
        mvc.perform(get(brandPath).header("Authorization", "Bearer stranger")).andExpect(status().isNotFound());
        mvc.perform(get(creatorPath).header("Authorization", "Bearer brand")).andExpect(status().isForbidden());
        mvc.perform(get(brandPath)).andExpect(status().isUnauthorized());
        campaignStatus.set("DRAFT");
        mvc.perform(get(creatorPath).header("Authorization", "Bearer creator")).andExpect(status().isNotFound());
    }

    @Test
    void theMoneyRoutesAreServedHereBehindTheRoleRulesTheMonolithHad() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
        long brand = user("BRAND");
        long admin = user("ADMIN");
        allowToken("brand", brand, "BRAND");
        allowToken("creator", user("CREATOR"), "CREATOR");
        allowToken("admin-password-only", admin, "ADMIN");
        when(decoder.decode("admin-mfa")).thenReturn(Jwt.withTokenValue("admin-mfa").header("alg", "RS256")
                .subject(Long.toString(admin)).claim("email", "admin@example.test").claim("role", "ADMIN")
                .claim("mfa", true).build());

        // Pay: a brand's login and an Idempotency-Key are required.
        String pay = "/api/brand/campaigns/1/payment";
        // Without a login the request is refused (the CSRF check answers first for a browser-style POST, the token-less
        // login check for the rest); with a valid CSRF token the answer is the 401 the SPA acts on.
        mvc.perform(post(pay)).andExpect(status().isForbidden());
        mvc.perform(post(pay).with(csrf())).andExpect(status().isUnauthorized());
        mvc.perform(post(pay).header("Authorization", "Bearer creator")).andExpect(status().isForbidden());
        mvc.perform(post(pay).header("Authorization", "Bearer brand")).andExpect(status().isBadRequest());

        // Payout review evidence: an admin with the second factor only.
        String review = "/api/admin/payouts/1/review-evidence";
        String evidence = "{\"evidenceReference\":\"ticket-1\",\"finding\":\"checked with the provider\"}";
        mvc.perform(post(review).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(evidence))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(review).header("Authorization", "Bearer brand").contentType(MediaType.APPLICATION_JSON)
                .content(evidence)).andExpect(status().isForbidden());
        mvc.perform(post(review).header("Authorization", "Bearer admin-password-only")
                .contentType(MediaType.APPLICATION_JSON).content(evidence)).andExpect(status().isForbidden());
        mvc.perform(post(review).header("Authorization", "Bearer admin-mfa").contentType(MediaType.APPLICATION_JSON)
                .content("{\"evidenceReference\":\"\",\"finding\":\"\"}")).andExpect(status().isBadRequest());

        // The provider's callback and the payer's return are public, and an unknown reference changes and reveals nothing.
        mvc.perform(get("/api/public/payments/callback").param("externalId", "demo:unknown"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/public/payments/return").param("externalId", "demo:unknown"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/brand/campaigns?payment=pending"));
        mvc.perform(get("/api/public/payments/demo").param("externalId", "demo:unknown"))
                .andExpect(status().isNotFound());
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.test", role);
    }

    private void allowToken(String token, long userId, String role) {
        when(decoder.decode(token)).thenReturn(Jwt.withTokenValue(token).header("alg", "RS256")
                .subject(Long.toString(userId)).claim("email", token + "@example.test").claim("role", role).build());
    }

    private static void stubCampaign(long id, long brand, long creator, AtomicReference<String> state) {
        String path = "/internal/campaigns/" + id + "/proof-context";
        campaign.createContext(path, exchange -> {
            try (exchange) {
                if (!INTERNAL_KEY.equals(exchange.getRequestHeaders().getFirst(InternalCampaignsV1.KEY_HEADER))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                var response = """
                        {"id":%d,"name":"Read test","status":"%s","brandId":%d,"creatorId":%d,
                         "currentProofRound":1,"screenshotsRequired":false}
                        """.formatted(id, state.get(), brand, creator).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Database {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));
        }
    }
}
