package com.flavors.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.Exchanges;
import com.flavors.contracts.events.v1.PaymentEscrowHeldV1;
import com.flavors.platform.messaging.MessagingTopology;
import com.flavors.platform.outbox.EventCodec;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * EEC-107's migration on a populated database: the service starts on V20, the data payment and campaign left behind is
 * written, then the real V21 runs. Its copy and its record of the holds payment already notified are what the consumer
 * then relies on: replaying those holds (an outbox replay, a repair) writes nothing.
 */
@SpringBootTest(properties = "spring.flyway.target=20")
@Import(NotificationIT.Containers.class)
class NotificationMigrationIT {

    private static final Instant HELD_AT = Instant.now().minus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);

    @Autowired JdbcTemplate jdbc;
    @Autowired Flyway flyway;
    @Autowired RabbitTemplate rabbit;
    @Autowired EventCodec codec;

    @Test
    void v21RecordsTheHoldsPaymentAlreadyNotifiedSoReplayingThemWritesNoMore() {
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("20");
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'B', 'C', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'C', 'Food', 'Beirut', 0, 0)", creator);

        // Held before EEC-107: payment wrote the brand's and the creator's notifications in the same transaction.
        long notified = campaign(brand, creator, "Notified", "ACTIVE", 6);
        long notifiedEscrow = escrow(notified, creator, true);
        legacyHeld(brand, notified);
        legacyHeld(creator, notified);
        // Held with no notification at all (seeded data): V21 still counts it as done, nobody is told days later.
        long silent = campaign(brand, creator, "Seeded", "ACTIVE", 4);
        long silentEscrow = escrow(silent, creator, true);
        // Not paid yet: held after V21, by the new payment.
        long waiting = campaign(brand, creator, "Waiting", "AWAITING_PAYMENT", 3);
        long waitingEscrow = escrow(waiting, creator, false);

        int executed = Flyway.configure().configuration(flyway.getConfiguration()).target("latest").load().migrate()
                .migrationsExecuted;

        assertThat(executed).as("V21 and whatever follows it").isPositive();
        assertThat(jdbc.queryForList("""
                SELECT campaign_id, brand_id, creator_id, name, campaign_version FROM notification_campaign
                WHERE campaign_id IN (?, ?, ?) ORDER BY campaign_id
                """, notified, silent, waiting)).containsExactly(
                copy(notified, brand, creator, "Notified", 6),
                copy(silent, brand, creator, "Seeded", 4),
                copy(waiting, brand, creator, "Waiting", 3));
        assertThat(jdbc.queryForList("SELECT escrow_id, campaign_id, notified_at FROM notification_escrow_held "
                + "ORDER BY escrow_id")).containsExactly(
                Map.of("escrow_id", notifiedEscrow, "campaign_id", notified, "notified_at", Timestamp.from(HELD_AT)),
                Map.of("escrow_id", silentEscrow, "campaign_id", silent, "notified_at", Timestamp.from(HELD_AT)));

        jdbc.update("UPDATE escrow_payment SET status = 'HELD', held_at = now() WHERE id = ?", waitingEscrow);
        publishHeld(notified, notifiedEscrow);
        publishHeld(silent, silentEscrow);
        awaitHandled(publishHeld(waiting, waitingEscrow));

        assertThat(held(notified)).containsExactly("Payment held (written by payment).",
                "Payment held (written by payment).");
        assertThat(held(silent)).isEmpty();
        assertThat(held(waiting)).containsExactly(
                "The payment for campaign Waiting is held in escrow, and the campaign is active.",
                "The payment for campaign Waiting is held in escrow, and the campaign is active.");
    }

    private Map<String, Object> copy(long campaign, long brand, long creator, String name, long version) {
        return Map.of("campaign_id", campaign, "brand_id", brand, "creator_id", creator, "name", name,
                "campaign_version", version);
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, 'test-only', ?) RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private long campaign(long brand, long creator, String name, String status, long version) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, start_date,
                    last_posting_date, state_version)
                VALUES (?, ?, ?, ?, 6000, current_date, current_date + 7, ?) RETURNING id
                """, Long.class, brand, creator, name, status, version);
    }

    private long escrow(long campaign, long creator, boolean held) {
        return jdbc.queryForObject("""
                INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at)
                VALUES (?, ?, 6000, 'DEMO', ?, ?) RETURNING id
                """, Long.class, campaign, creator, held ? "HELD" : "PENDING",
                held ? Timestamp.from(HELD_AT) : null);
    }

    private void legacyHeld(long userId, long campaign) {
        jdbc.update("INSERT INTO notification (user_id, campaign_id, type, message) VALUES (?, ?, 'ESCROW_HELD', ?)",
                userId, campaign, "Payment held (written by payment).");
    }

    private List<String> held(long campaign) {
        return jdbc.queryForList("SELECT message FROM notification WHERE campaign_id = ? AND type = 'ESCROW_HELD' "
                + "ORDER BY id", String.class, campaign);
    }

    private void awaitHandled(UUID messageId) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM inbox WHERE consumer = ? AND message_id = ?
                        """, Long.class, MessagingTopology.NOTIFICATION_EVENTS_QUEUE, messageId)).isOne());
    }

    /** As payment publishes it (see NotificationIT). */
    private UUID publishHeld(long campaign, long escrowId) {
        UUID messageId = UUID.randomUUID();
        var envelope = new EventEnvelope<>(messageId, PaymentEscrowHeldV1.TYPE, PaymentEscrowHeldV1.VERSION, null,
                Instant.now(), "escrow_payment", String.valueOf(escrowId), null,
                new PaymentEscrowHeldV1(campaign, escrowId, 6000, escrowId + 100, Instant.now()));
        rabbit.send(Exchanges.EVENTS, envelope.type(), MessageBuilder.withBody(codec.encode(envelope))
                .setContentType("application/json").setType(envelope.type()).setMessageId(messageId.toString())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT).build());
        return messageId;
    }
}
