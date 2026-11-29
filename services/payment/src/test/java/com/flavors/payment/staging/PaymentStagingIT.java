package com.flavors.payment.staging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import com.flavors.payment.controller.AdminPayoutController;
import com.flavors.payment.controller.BrandPaymentController;
import com.flavors.payment.controller.DemoCheckoutController;
import com.flavors.payment.controller.PaymentCallbackController;
import com.flavors.payment.messaging.PaymentMessaging;
import com.flavors.payment.service.impl.EscrowPayoutJob;
import com.flavors.payment.service.impl.PaymentReconciliationJob;
import com.flavors.platform.outbox.OutboxRelay;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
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
    @Autowired ApplicationContext application;
    @MockitoBean JwtDecoder decoder;
    @LocalServerPort int port;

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
    void deploymentIsReadyWithoutRegisteringMoneyRoutesWorkersOrConsumers() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
        mvc.perform(get("/api/public/payments/demo").param("externalId", "demo:staged"))
                .andExpect(status().isNotFound());
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                + "/api/public/payments/demo?externalId=demo:staged")).build();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(404);
        }
        for (Class<?> component : new Class<?>[]{
                BrandPaymentController.class, DemoCheckoutController.class, PaymentCallbackController.class,
                AdminPayoutController.class, PaymentReconciliationJob.class, EscrowPayoutJob.class,
                PaymentMessaging.class, OutboxRelay.class
        }) {
            assertThat(application.getBeansOfType(component)).isEmpty();
        }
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
