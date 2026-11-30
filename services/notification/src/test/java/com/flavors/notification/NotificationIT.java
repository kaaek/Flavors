package com.flavors.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.Exchanges;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.platform.messaging.MessagingTopology;
import com.flavors.platform.outbox.EventCodec;
import com.flavors.repository.NotificationRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest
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

    @Autowired JdbcTemplate jdbc;
    @Autowired RabbitTemplate rabbit;
    @Autowired EventCodec codec;
    @Autowired NotificationRepository notifications;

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
    }

    @Test
    void aRedeliveredProofEventWritesOneBrandNotificationAndLeavesOtherRowsAlone() {
        legacyNotification(brand, "ESCROW_HELD", "Payment held.");
        UUID proof = UUID.randomUUID();
        UUID marker = UUID.randomUUID();
        publish(proof, "ACTIVE", "PROOF_SUBMITTED", 2);
        publish(proof, "ACTIVE", "PROOF_SUBMITTED", 2);
        publish(marker, "AWAITING_PAYMENT", "ACTIVE", 1);

        // The marker is consumed after both copies of the proof event, so everything has been handled.
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM inbox WHERE consumer = ? AND message_id = ?
                        """, Long.class, MessagingTopology.NOTIFICATION_EVENTS_QUEUE, marker)).isOne());

        assertThat(notifications(brand)).containsExactly(
                "PROOF_SUBMITTED|The delivery proof for campaign Launch is ready to review.",
                "ESCROW_HELD|Payment held.");
        assertThat(notifications(creator)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT campaign_id FROM notification WHERE type = 'PROOF_SUBMITTED'",
                Long.class)).isEqualTo(campaign);
    }

    /** Through the moved "newest first" query, which EEC-59 will serve. */
    private List<String> notifications(long userId) {
        return notifications.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .map(n -> n.getType() + "|" + n.getMessage())
                .toList();
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, 'test-only', ?) RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role);
    }

    /** An hour old, so "newest first" never depends on the database and test clocks agreeing. */
    private void legacyNotification(long userId, String type, String message) {
        jdbc.update("""
                INSERT INTO notification (user_id, campaign_id, type, message, created_at)
                VALUES (?, ?, ?, ?, now() - interval '1 hour')
                """, userId, campaign, type, message);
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
