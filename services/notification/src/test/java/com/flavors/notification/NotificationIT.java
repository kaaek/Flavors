package com.flavors.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.Exchanges;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.platform.outbox.EventCodec;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest
@AutoConfigureMockMvc
@Import(NotificationIT.Containers.class)
class NotificationIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {

        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));
        }

        @Bean
        @ServiceConnection
        RabbitMQContainer rabbit() {
            return new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-alpine"));
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired RabbitTemplate rabbit;
    @Autowired EventCodec codec;
    @MockitoBean JwtDecoder decoder;

    private long brand;
    private long creator;
    private long campaign;

    @BeforeEach
    void insertAccounts() {
        brand = user("BRAND");
        creator = user("CREATOR");
        jdbc.update("""
                INSERT INTO brand (user_id, business_name, contact_person, phone)
                VALUES (?, 'Brand', 'Contact', '5551234')
                """, brand);
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents) VALUES (?, 'Creator', 'Food', 'Beirut', 5000, 10000)
                """, creator);
        campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents,
                    start_date, last_posting_date)
                VALUES (?, ?, 'Launch', 'PROOF_SUBMITTED', 6000, current_date, current_date + 7) RETURNING id
                """, Long.class, brand, creator);
        token("brand-token", brand, "BRAND");
        token("creator-token", creator, "CREATOR");
    }

    @Test
    void readsOnlyTheSignedInUsersExistingNotificationsNewestFirst() throws Exception {
        legacyNotification(brand, "CAMPAIGN_ACCEPTED", "Campaign accepted.");
        legacyNotification(creator, "PRIVATE", "Another account's notification.");
        long latest = legacyNotification(brand, "ESCROW_HELD", "Payment held.");

        mvc.perform(get("/api/notifications")).andExpect(status().isUnauthorized());
        token("pending-admin", user("ADMIN"), "ADMIN");
        inbox("pending-admin").andExpect(status().isForbidden());
        inbox("brand-token").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(latest))
                .andExpect(jsonPath("$[0].campaignId").value(campaign))
                .andExpect(jsonPath("$[0].type").value("ESCROW_HELD"))
                .andExpect(jsonPath("$[0].userId").doesNotExist())
                .andExpect(jsonPath("$[1].type").value("CAMPAIGN_ACCEPTED"));
        inbox("creator-token").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].type").value("PRIVATE"));
    }

    @Test
    void aRedeliveredProofEventCreatesOneBrandNotificationAndLeavesLegacyKindsAlone() throws Exception {
        legacyNotification(brand, "ESCROW_HELD", "Payment held.");
        UUID first = UUID.randomUUID();
        UUID marker = UUID.randomUUID();
        publish(first, "ACTIVE", "PROOF_SUBMITTED", 2);
        publish(first, "ACTIVE", "PROOF_SUBMITTED", 2);
        publish(marker, "AWAITING_PAYMENT", "ACTIVE", 1);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM inbox WHERE consumer = ? AND message_id = ?
                        """, Long.class, NotificationMessaging.QUEUE, marker)).isOne());

        inbox("brand-token").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].campaignId").value(campaign))
                .andExpect(jsonPath("$[0].type").value("PROOF_SUBMITTED"))
                .andExpect(jsonPath("$[0].message").value("The delivery proof for campaign Launch is ready to review."))
                .andExpect(jsonPath("$[1].type").value("ESCROW_HELD"));
        inbox("creator-token").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    private ResultActions inbox(String bearer) throws Exception {
        return mvc.perform(get("/api/notifications").header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer));
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, 'test-only', ?) RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private long legacyNotification(long userId, String type, String message) {
        return jdbc.queryForObject("""
                INSERT INTO notification (user_id, campaign_id, type, message, created_at)
                VALUES (?, ?, ?, ?, now() - interval '1 hour') RETURNING id
                """, Long.class, userId, campaign, type, message);
    }

    private void token(String value, long userId, String role) {
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(String.valueOf(userId)).claim("role", role).claim("mfa", false).build());
    }

    private void publish(UUID messageId, String fromStatus, String toStatus, long version) {
        Instant now = Instant.now();
        var payload = new CampaignStatusChangedV1(campaign, brand, creator, "Launch",
                fromStatus, toStatus, version, now);
        var envelope = new EventEnvelope<>(messageId, CampaignStatusChangedV1.TYPE, CampaignStatusChangedV1.VERSION,
                null, now, "campaign", String.valueOf(campaign), version, payload);
        rabbit.send(Exchanges.EVENTS, envelope.type(), MessageBuilder.withBody(codec.encode(envelope))
                .setContentType("application/json").setType(envelope.type()).setMessageId(messageId.toString())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT).build());
    }
}
