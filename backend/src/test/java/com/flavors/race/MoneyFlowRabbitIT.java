package com.flavors.race;

import static com.flavors.platform.messaging.MessagingTopology.NOTIFICATION_EVENTS_QUEUE;
import static com.flavors.platform.messaging.MessagingTopology.OFFER_EVENTS_QUEUE;
import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.contracts.events.v1.PaymentEscrowHeldV1;
import com.flavors.contracts.events.v1.ProofSubmissionSubmittedV1;
import com.flavors.payment.provider.ProviderPaymentStatus;
import com.flavors.payment.provider.SimulatedPaymentProvider;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.payment.service.PaymentService;
import com.flavors.platform.outbox.EventCodec;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.proof.FakeProofConfiguration;
import com.flavors.support.LockChoreography;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * EEC-95 P2c, the money flow on the real thing: Postgres, RabbitMQ, the outbox relay, the queues with their retry and
 * dead-letter topology and the consumers with their inboxes, all running as they do in a deployment (the other race tests
 * carry messages with {@code InProcessBus}, which is exact about order but is not a broker).
 *
 * <p>Two things only a broker can show: that a message the relay publishes <em>again</em> (it crashed after the broker's
 * confirm and before marking the row) changes nothing downstream, and that nothing is lost when the broker is unreachable
 * in the middle of a saga (design T13 and T28 on the real flow). The tests wait for conditions, never for time.
 */
@ActiveProfiles("test")
@Import(MoneyFlowRabbitIT.RealInfrastructure.class)
@SpringBootTest(properties = {
        "flavors.payout.mode=simulated",
        "flavors.payment.deadline-expiration-cron=-",
        "flavors.platform.outbox.relay-enabled=true",
        "flavors.platform.outbox.poll-interval=100ms",
        "flavors.platform.outbox.confirm-timeout=2s",
        "flavors.platform.messaging.retry-delays=1s",
        "spring.rabbitmq.listener.simple.auto-startup=true"})
class MoneyFlowRabbitIT {

    @TestConfiguration(proxyBeanMethods = false)
    @Import(FakeProofConfiguration.class)
    static class RealInfrastructure {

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

    @Autowired PaymentService payments;
    @Autowired SimulatedPaymentProvider simulated;
    @Autowired ProofReviewService reviews;
    @Autowired EscrowPayoutService payouts;
    @Autowired OutboxWriter outbox;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired RabbitMQContainer rabbit;
    @Autowired RabbitTemplate amqp;
    @Autowired EventCodec codec;
    @Autowired AdminCampaignService adminCampaigns;

    @Test
    void adminRemovalRoutesTheCommittedEventToTheOfferQueueWhileOfferIsOffline() {
        Fixture f = fixture();
        adminCampaigns.remove(f.campaign(), user("ADMIN"), "Rules violation");
        until(() -> count("SELECT count(*) FROM outbox WHERE type = 'campaign.status-changed' "
                + "AND aggregate_id = ?::text AND published_at IS NOT NULL", f) == 1,
                "the relay publishes while the offer queue has no listener");

        List<CampaignStatusChangedV1> received = new ArrayList<>();
        until(() -> {
            // Single-active quorum queues use a subscription, which the timed receive opens.
            var message = amqp.receive(OFFER_EVENTS_QUEUE, 500);
            if (message != null) {
                var change = codec.decode(message.getBody(), CampaignStatusChangedV1.class).payload();
                if (change.campaignId() == f.campaign()) {
                    received.add(change);
                }
            }
            return !received.isEmpty();
        }, "offer's durable queue receives the removal");

        assertThat(received).singleElement().satisfies(change -> {
            assertThat(change.fromStatus()).isEqualTo("AWAITING_PAYMENT");
            assertThat(change.toStatus()).isEqualTo("REMOVED");
            assertThat(change.campaignVersion()).isGreaterThan(0);
        });
        assertThat(campaign(f)).isEqualTo("REMOVED");
        assertThat(deadLetters()).isEmpty();
    }

    @Test // EEC-103 review: campaign declares the notification queue too, so an event published before notification
          // first starts (or while it is down) waits in the queue instead of being dropped
    void aProofSubmittedWhileNotificationIsOfflineWaitsInTheNotificationQueue() {
        Fixture f = fixture();
        payments.startPayment(f.brand(), f.campaign(), UUID.randomUUID().toString());
        String reference = jdbc.queryForObject("SELECT t.provider_ref FROM payment_transaction t JOIN escrow_payment e "
                + "ON t.escrow_id = e.id WHERE e.campaign_id = ?", String.class, f.campaign());
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        payments.reconcile(reference);
        until(() -> "ACTIVE".equals(campaign(f)), "the charge activates the campaign");
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, f.campaign());
        tx.executeWithoutResult(s -> outbox.write(ProofSubmissionSubmittedV1.TYPE, 1, "proof_submission",
                String.valueOf(submission), null,
                new ProofSubmissionSubmittedV1(f.campaign(), submission, 1, f.creator(), Instant.now())));
        until(() -> "PROOF_SUBMITTED".equals(campaign(f)), "campaign accepts the proof");

        // No notification service runs in this test: the queue exists only because campaign and payment declared it.
        // It holds the hold (EEC-107) as well as the proof submission.
        List<CampaignStatusChangedV1> received = new ArrayList<>();
        List<PaymentEscrowHeldV1> holds = new ArrayList<>();
        until(() -> {
            var message = amqp.receive(NOTIFICATION_EVENTS_QUEUE, 500);
            if (message != null && CampaignStatusChangedV1.TYPE.equals(message.getMessageProperties().getType())) {
                var change = codec.decode(message.getBody(), CampaignStatusChangedV1.class).payload();
                if (change.campaignId() == f.campaign()) {
                    received.add(change);
                }
            } else if (message != null && PaymentEscrowHeldV1.TYPE.equals(message.getMessageProperties().getType())) {
                var held = codec.decode(message.getBody(), PaymentEscrowHeldV1.class).payload();
                if (held.campaignId() == f.campaign()) {
                    holds.add(held);
                }
            }
            return !holds.isEmpty() && received.stream().anyMatch(change -> "PROOF_SUBMITTED".equals(change.toStatus()));
        }, "the notification queue holds the hold and the proof submission");

        assertThat(holds).singleElement().satisfies(held -> assertThat(held.escrowId()).isEqualTo(
                jdbc.queryForObject("SELECT id FROM escrow_payment WHERE campaign_id = ?", Long.class, f.campaign())));

        assertThat(received).last().satisfies(change -> {
            assertThat(change.toStatus()).isEqualTo("PROOF_SUBMITTED");
            assertThat(change.brandId()).isEqualTo(f.brand());
            assertThat(change.name()).isEqualTo("Broker");
        });
        assertThat(deadLetters()).isEmpty();
    }

    @Test // T13, T16 on the real broker: the whole saga, then the relay publishes every row of the outbox again
    void theSagaCompletesOverTheBrokerAndPublishingTheWholeOutboxAgainChangesNothing() throws Exception {
        Fixture f = fixture();

        payments.startPayment(f.brand(), f.campaign(), UUID.randomUUID().toString());
        String reference = jdbc.queryForObject("SELECT t.provider_ref FROM payment_transaction t JOIN escrow_payment e "
                + "ON t.escrow_id = e.id WHERE e.campaign_id = ?", String.class, f.campaign());
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        payments.reconcile(reference);
        until(() -> "ACTIVE".equals(campaign(f)) && "HELD".equals(escrow(f)), "the charge activates and holds");

        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, f.campaign());
        tx.executeWithoutResult(s -> outbox.write(ProofSubmissionSubmittedV1.TYPE, 1, "proof_submission",
                String.valueOf(submission), null,
                new ProofSubmissionSubmittedV1(f.campaign(), submission, 1, f.creator(), Instant.now())));
        until(() -> "PROOF_SUBMITTED".equals(campaign(f)), "campaign accepts the proof");

        reviews.review(f.brand(), f.campaign(), submission, new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
        until(() -> count("SELECT count(*) FROM escrow_release_operation WHERE escrow_id IN "
                + "(SELECT id FROM escrow_payment WHERE campaign_id = ?)", f) == 1, "payment executes the release");

        assertThat(payouts.processPendingPayouts()).isEqualTo(1);
        until(() -> "COMPLETED".equals(campaign(f)), "the confirmed payout completes the campaign");
        quiet();
        String before = snapshot(f);
        int published = jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL", Integer.class);
        assertThat(published).isGreaterThan(8);

        // The relay crashed after the broker's confirms and before it marked the rows: it sends all of them again.
        jdbc.update("UPDATE outbox SET published_at = NULL");
        until(() -> jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Integer.class) == 0,
                "the relay republishes");
        quiet();

        assertThat(snapshot(f)).isEqualTo(before);
        assertThat(deadLetters()).isEmpty();
    }

    @Test // T28 on the real flow: the broker is unreachable when the brand approves; nothing is lost and it completes after
    void anApprovalMadeWhileTheBrokerIsUnreachableIsExecutedWhenItIsBack() throws Exception {
        Fixture f = fixture();
        jdbc.update("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 65000, 'test-only', 'HELD', now())", f.campaign(), f.creator());
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, f.campaign());
        jdbc.update("UPDATE campaign SET status = 'PROOF_SUBMITTED', current_submission_id = ?, "
                + "current_submission_round = 1, proof_review_deadline = now() + interval '5 days' WHERE id = ?",
                submission, f.campaign());
        quiet();

        rabbit.getDockerClient().pauseContainerCmd(rabbit.getContainerId()).exec();
        try {
            reviews.review(f.brand(), f.campaign(), submission, new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
            // The decision is committed with its command; the command cannot travel.
            assertThat(count("SELECT count(*) FROM outbox WHERE type = 'payment.cmd.authorize-release' "
                    + "AND payload->>'campaignId' = ?::text AND published_at IS NULL", f)).isEqualTo(1);
            assertThat(campaignColumn(f, "release_source")).isEqualTo("APPROVAL");
            assertThat(count("SELECT count(*) FROM escrow_release_operation WHERE escrow_id IN "
                    + "(SELECT id FROM escrow_payment WHERE campaign_id = ?)", f)).isZero();
        } finally {
            rabbit.getDockerClient().unpauseContainerCmd(rabbit.getContainerId()).exec();
        }

        until(() -> count("SELECT count(*) FROM escrow_release_operation WHERE escrow_id IN "
                + "(SELECT id FROM escrow_payment WHERE campaign_id = ?)", f) == 1, "the command is delivered after recovery");
        assertThat(payouts.processPendingPayouts()).isEqualTo(1);
        until(() -> "COMPLETED".equals(campaign(f)), "the campaign completes");
        quiet();
        assertThat(deadLetters()).isEmpty();
        assertThat(count("SELECT count(*) FROM outbox WHERE type = 'payment.cmd.authorize-release' "
                + "AND payload->>'campaignId' = ?::text", f)).isEqualTo(1);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    /** Waits until the relay and the queues consumed by this backend-only test are idle. */
    private void quiet() {
        until(this::moneyFlowIdle, "the relay and the queues are quiet");
        // One more look: a consumer may have written a reply between the two reads above.
        until(this::moneyFlowIdle, "the replies are delivered too");
    }

    private boolean moneyFlowIdle() {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Integer.class) == 0
                && queueDepths().entrySet().stream()
                        // Their services do not run here; campaign only declares their queues (they fill up).
                        .filter(entry -> !OFFER_EVENTS_QUEUE.equals(entry.getKey())
                                && !NOTIFICATION_EVENTS_QUEUE.equals(entry.getKey()))
                        .allMatch(entry -> entry.getValue() == 0);
    }

    private Map<String, Integer> queueDepths() {
        try {
            var result = rabbit.execInContainer("rabbitmqctl", "list_queues", "-q", "name", "messages");
            Map<String, Integer> depths = new HashMap<>();
            for (String line : result.getStdout().split("\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length == 2 && parts[1].matches("\\d+")) { // the header line is "name messages"
                    depths.put(parts[0], Integer.parseInt(parts[1]));
                }
            }
            return depths;
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> deadLetters() {
        return queueDepths().entrySet().stream().filter(e -> e.getKey().endsWith(".dlq") && e.getValue() > 0)
                .map(e -> e.getKey() + "=" + e.getValue()).toList();
    }

    private String snapshot(Fixture f) {
        StringBuilder out = new StringBuilder();
        out.append(jdbc.queryForList("SELECT status, state_version, activated_charge_txn_id, release_authorized_at, "
                + "release_source, release_review_id, release_submission_id, money_outcome FROM campaign WHERE id = ?",
                f.campaign())).append('\n');
        out.append(jdbc.queryForList("SELECT status, amount_cents, fee_cents, creator_net_cents, last_campaign_version "
                + "FROM escrow_payment WHERE campaign_id = ?", f.campaign())).append('\n');
        out.append(jdbc.queryForList("SELECT status, dispatch_attempts, query_attempts FROM escrow_release_operation "
                + "WHERE escrow_id IN (SELECT id FROM escrow_payment WHERE campaign_id = ?)", f.campaign())).append('\n');
        for (String table : List.of("audit_log", "outbox", "inbox", "notification", "payment_transaction",
                "escrow_release_operation", "proof_review")) {
            out.append(table).append('=').append(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class))
                    .append('\n');
        }
        return out.toString();
    }

    private static void until(java.util.function.BooleanSupplier condition, String what) {
        LockChoreography.until(condition, "timed out waiting until " + what);
    }

    private String campaign(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign());
    }

    private Object campaignColumn(Fixture f, String column) {
        return jdbc.queryForList("SELECT " + column + " FROM campaign WHERE id = ?", f.campaign()).get(0).get(column);
    }

    private String escrow(Fixture f) {
        List<String> found = jdbc.queryForList("SELECT status FROM escrow_payment WHERE campaign_id = ?", String.class,
                f.campaign());
        return found.isEmpty() ? null : found.get(0);
    }

    /** Counts rows with the campaign id as the one parameter (the SQL may use it as bigint or as text). */
    private int count(String sql, Fixture f) {
        return jdbc.queryForObject(sql, Integer.class, f.campaign());
    }

    private Fixture fixture() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'K', '70000000')",
                brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Lara', 'Burgers', 'Beirut', 1000, 5000)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Broker', 'AWAITING_PAYMENT', 50000, 65000, current_date - 1, current_date + 10,
                        now() - interval '2 days', now() - interval '1 day', now() + interval '2 days')
                RETURNING id
                """, Long.class, brand, creator);
        return new Fixture(brand, creator, campaign);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long creator, long campaign) {
    }
}
