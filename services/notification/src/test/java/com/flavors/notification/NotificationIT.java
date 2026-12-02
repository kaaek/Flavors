package com.flavors.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.Exchanges;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.contracts.events.v1.PaymentEscrowHeldV1;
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

    private static final String HELD_MESSAGE = "The payment for campaign Launch is held in escrow, and the campaign is active.";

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
    void redeliveredProfileDecisionsNotifyOnlyTheCreatorOnce() {
        for (var decision : com.flavors.contracts.events.v1.CreatorProfileReviewedV1.Decision.values()) {
            var review = new com.flavors.contracts.events.v1.CreatorProfileReviewedV1(creator, decision);
            UUID id = UUID.randomUUID();
            publish(id, "creator.profile-reviewed", 1, "creator_profile", Long.toString(creator), null, review);
            publish(id, "creator.profile-reviewed", 1, "creator_profile", Long.toString(creator), null, review);
            awaitHandled(id);
            assertThat(jdbc.queryForList("""
                    SELECT user_id, campaign_id, email_status FROM notification
                    WHERE type = ? AND user_id IN (?, ?)
                    """, "CREATOR_" + decision.name(), creator, brand))
                    .singleElement().satisfies(row -> assertThat(row).containsEntry("user_id", creator)
                            .containsEntry("campaign_id", null).containsEntry("email_status", "PENDING"));
        }
    }

    @Test
    void aRedeliveredProofEventWritesOneBrandNotificationAndLeavesOtherRowsAlone() {
        legacyNotification(brand, "ESCROW_HELD", "Payment held.");
        UUID proof = UUID.randomUUID();
        statusChanged(proof, "ACTIVE", "PROOF_SUBMITTED", 2, "Launch");
        statusChanged(proof, "ACTIVE", "PROOF_SUBMITTED", 2, "Launch");
        awaitHandled(statusChanged(UUID.randomUUID(), "AWAITING_PAYMENT", "ACTIVE", 1, "Launch"));

        assertThat(notifications(brand)).containsExactly(
                "PROOF_SUBMITTED|The delivery proof for campaign Launch is ready to review.",
                "ESCROW_HELD|Payment held.");
        assertThat(notifications(creator)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT campaign_id FROM notification WHERE type = 'PROOF_SUBMITTED'",
                Long.class)).isEqualTo(campaign);
    }

    /** EEC-107: payment.escrow-held becomes the brand's and the creator's notifications, once per escrow. */
    @Test
    void theHoldNotificationIsWrittenOnceWhateverRepairsAndRedeliveriesFollow() {
        long escrow = campaign * 10 + 1;
        UUID held = UUID.randomUUID();

        // The hold arrives before campaign.status-changed has filled the copy: it waits instead of writing a notification
        // without names.
        publishHeld(held, escrow);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
                .until(() -> heldNotifications(brand) == 0 && heldNotifications(creator) == 0);

        // The copy arrives (the newer transition first, then a late older one that must not overwrite it), and the
        // waiting hold goes through on its next attempt.
        statusChanged(UUID.randomUUID(), "AWAITING_PAYMENT", "ACTIVE", 5, "Launch");
        statusChanged(UUID.randomUUID(), "AWAITING_CREATOR", "AWAITING_PAYMENT", 4, "Old name");
        await().atMost(Duration.ofSeconds(15)).until(() -> heldNotifications(creator) == 1);

        // Redeliveries of the same message, and a repair that publishes the hold again under a new message id.
        publishHeld(held, escrow);
        publishHeld(held, escrow);
        publishHeld(UUID.randomUUID(), escrow);
        awaitHandled(publishHeld(UUID.randomUUID(), escrow));

        assertThat(notifications(brand)).containsExactly("ESCROW_HELD|" + HELD_MESSAGE);
        assertThat(notifications(creator)).containsExactly("ESCROW_HELD|" + HELD_MESSAGE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification WHERE campaign_id = ? AND type = 'ESCROW_HELD'",
                Long.class, campaign)).isEqualTo(2);
    }

    /**
     * Rollout: a payment from before EEC-107 still running after V21 writes the two notifications itself, in the
     * transaction that records the event. Its event then finds them and writes no more, now or on a replay.
     * (Escrows held before V21: {@code NotificationMigrationIT}.)
     */
    @Test
    void aHoldAPaymentFromBeforeEec107AlreadyNotifiedGetsNoMore() {
        long escrow = campaign * 10 + 2;
        legacyNotification(brand, "ESCROW_HELD", "Held by the old payment.");
        legacyNotification(creator, "ESCROW_HELD", "Held by the old payment.");
        statusChanged(UUID.randomUUID(), "AWAITING_PAYMENT", "ACTIVE", 5, "Launch");

        UUID held = publishHeld(UUID.randomUUID(), escrow);
        awaitHandled(held);
        publishHeld(held, escrow);
        awaitHandled(publishHeld(UUID.randomUUID(), escrow));

        assertThat(notifications(brand)).containsExactly("ESCROW_HELD|Held by the old payment.");
        assertThat(notifications(creator)).containsExactly("ESCROW_HELD|Held by the old payment.");
    }

    /** Waits until the consumer has committed this message (its inbox row), so everything published before it is done. */
    private void awaitHandled(UUID messageId) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM inbox WHERE consumer = ? AND message_id = ?
                        """, Long.class, MessagingTopology.NOTIFICATION_EVENTS_QUEUE, messageId)).isOne());
    }

    /** Through the moved "newest first" query, which EEC-59 will serve. */
    private List<String> notifications(long userId) {
        return notifications.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .map(n -> n.getType() + "|" + n.getMessage())
                .toList();
    }

    private long heldNotifications(long userId) {
        return jdbc.queryForObject("SELECT count(*) FROM notification WHERE user_id = ? AND type = 'ESCROW_HELD'",
                Long.class, userId);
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

    private UUID statusChanged(UUID messageId, String fromStatus, String toStatus, long version, String name) {
        var payload = new CampaignStatusChangedV1(campaign, brand, creator, name, fromStatus, toStatus, version,
                Instant.now());
        return publish(messageId, CampaignStatusChangedV1.TYPE, CampaignStatusChangedV1.VERSION, "campaign",
                String.valueOf(campaign), version, payload);
    }

    /** As payment publishes it: the escrow is the aggregate, and it carries no names or user ids. */
    private UUID publishHeld(UUID messageId, long escrowId) {
        var payload = new PaymentEscrowHeldV1(campaign, escrowId, 6000, escrowId + 100, Instant.now());
        return publish(messageId, PaymentEscrowHeldV1.TYPE, PaymentEscrowHeldV1.VERSION, "escrow_payment",
                String.valueOf(escrowId), null, payload);
    }

    private UUID publish(UUID messageId, String type, int version, String aggregateType, String aggregateId,
                         Long stateVersion, Object payload) {
        var envelope = new EventEnvelope<>(messageId, type, version, null, Instant.now(), aggregateType, aggregateId,
                stateVersion, payload);
        rabbit.send(Exchanges.EVENTS, envelope.type(), MessageBuilder.withBody(codec.encode(envelope))
                .setContentType("application/json").setType(envelope.type()).setMessageId(messageId.toString())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT).build());
        return messageId;
    }
}
