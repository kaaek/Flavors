package com.flavors.payment.staging;

import static com.flavors.platform.messaging.MessagingTopology.NOTIFICATION_EVENTS_QUEUE;
import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.contracts.Exchanges;
import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.commands.v1.SettleDisputeV1;
import com.flavors.contracts.events.v1.PaymentCommandRejectedV1;
import com.flavors.contracts.events.v1.PaymentDisputeSettledV1;
import com.flavors.contracts.events.v1.PaymentEscrowFrozenV1;
import com.flavors.contracts.events.v1.PaymentEscrowHeldV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.contracts.events.v1.PaymentEscrowReleasedV1;
import com.flavors.contracts.events.v1.PaymentPayoutConfirmedV1;
import com.flavors.contracts.events.v1.PaymentReleaseAuthorizedV1;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.payment.service.EscrowSettlementService;
import com.flavors.payment.service.PaymentService;
import com.flavors.platform.outbox.EventCodec;
import com.flavors.platform.outbox.OutboxWriter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * EEC-95 payment cutover: the payment service as its own process on a real Postgres and a real RabbitMQ, the way
 * {@code MoneyFlowRabbitIT} (backend) runs the whole saga on them, now with the other half played over the contracts.
 *
 * <p>The payment service is the only application context here: its relay, its queue listeners, its jobs. Campaign is
 * played by what campaign is to payment, nothing else: an HTTP server answering the internal REST contract
 * ({@code InternalCampaignsV1}, read by the service's {@code RestCampaignFacade}) and a writer of
 * <em>commands</em> into the shared {@code outbox} table, which the relay publishes to the broker as campaign's relay does.
 * The test reads what payment answers from its own queue bound to the events exchange, as campaign's consumers would.
 * Campaign's own half against the same payment is {@code MoneyFlowRabbitIT} and the compose run of
 * {@code deploy/compose/e2e/race_contract_e2e.py}.
 *
 * <p>What it proves that no in-process test can: payment's consumers receive the commands from the broker and execute
 * them (authorize release, freeze, settle a dispute, and the refund of each of the three reasons campaign sends:
 * {@code CANCELLED_BEFORE_WORK}, {@code NO_PROOF_BY_DEADLINE}, {@code REMOVED_BY_ADMIN}); each queue has exactly one
 * consumer; a message the relay publishes again changes nothing; nothing is dead-lettered. The tests wait for conditions,
 * never for time.
 */
@ActiveProfiles("test")
@Import(PaymentCutoverRabbitIT.RealInfrastructure.class)
@SpringBootTest(properties = {
        "flavors.whish.mode=demo",
        "flavors.payout.mode=simulated",
        "flavors.platform.outbox.relay-enabled=true",
        "flavors.platform.outbox.poll-interval=100ms",
        "flavors.platform.outbox.confirm-timeout=2s",
        "flavors.platform.messaging.retry-delays=1s",
        "spring.rabbitmq.listener.simple.auto-startup=true"})
class PaymentCutoverRabbitIT {

    private static final String INTERNAL_KEY = "test-internal-key";
    private static final String CAMPAIGN_SIDE_QUEUE = "test.campaign-side";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern CAMPAIGN_PATH = Pattern.compile("/internal/campaigns/(\\d+)/([a-z-]+)");
    private static HttpServer campaignServer;
    private static final Map<Long, CampaignState> CAMPAIGNS = new ConcurrentHashMap<>();

    @TestConfiguration(proxyBeanMethods = false)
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

    @DynamicPropertySource
    static void campaignStandIn(DynamicPropertyRegistry registry) throws IOException {
        campaignServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        campaignServer.createContext("/internal/campaigns", PaymentCutoverRabbitIT::answerAsCampaign);
        campaignServer.start();
        registry.add("flavors.campaign.base-url", () -> "http://127.0.0.1:" + campaignServer.getAddress().getPort());
        registry.add("flavors.internal.key", () -> INTERNAL_KEY);
    }

    @AfterAll
    static void stopCampaign() {
        if (campaignServer != null) {
            campaignServer.stop(0);
        }
    }

    @Autowired PaymentService payments;
    @Autowired EscrowPayoutService payouts;
    @Autowired EscrowSettlementService settlements;
    @Autowired DemoPaymentProvider demo;
    @Autowired OutboxWriter outbox;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired RabbitMQContainer rabbit;
    @Autowired RabbitTemplate amqp;
    @Autowired RabbitAdmin admin;
    @Autowired EventCodec codec;

    /** What campaign told payment last, per campaign: payment reads it over HTTP like it reads the real thing. */
    private record CampaignState(long brandId, long creatorId, long agreedCents, String status, long version,
                                 Long submissionId, Long reviewId, boolean releaseAuthorized, Long disputeId,
                                 Integer sharePercent) {
        CampaignState with(String status, long version) {
            return new CampaignState(brandId, creatorId, agreedCents, status, version, submissionId, reviewId,
                    releaseAuthorized, disputeId, sharePercent);
        }
    }

    // ---- the saga: pay, hold, authorize the release, pay out ---------------------------------------------------------

    @Test
    void payHoldAuthorizeReleaseAndPayOutRunInThePaymentServiceOverTheBroker() throws Exception {
        listenAsCampaign();
        Fixture f = fixture();
        CAMPAIGNS.put(f.campaign(), new CampaignState(f.brand(), f.creator(), 65_000, "AWAITING_PAYMENT", 1, null, null,
                false, null, null));

        String checkout = payments.startPayment(f.brand(), f.campaign(), UUID.randomUUID().toString()).checkoutUrl();
        String reference = URI.create(checkout).getQuery().substring("externalId=".length());
        assertThat(demo.submitTestCard(reference, DemoPaymentProvider.APPROVED_CARD)).isTrue();
        // The paid callback activates the campaign over its REST contract, then holds the escrow.
        assertThat(payments.reconcile(reference).orElseThrow().held()).isTrue();
        CAMPAIGNS.computeIfPresent(f.campaign(), (id, state) -> state.with("ACTIVE", 2));
        PaymentEscrowHeldV1 held = heard(PaymentEscrowHeldV1.TYPE, PaymentEscrowHeldV1.class, f);
        assertThat(held.amountCents()).as("campaign hears the hold over the broker").isEqualTo(65_000);
        // EEC-107: payment declares the notification queue too, so the hold waits there for the notification service
        // (which does not run here, and campaign, the other declarer, is only a stand-in).
        assertThat(waitingForNotification(f).escrowId()).isEqualTo(held.escrowId());

        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, f.campaign());
        long version = 5;
        CAMPAIGNS.computeIfPresent(f.campaign(), (id, state) -> new CampaignState(state.brandId(), state.creatorId(),
                state.agreedCents(), "PROOF_APPROVED", version, submission, null, true, null, null));
        send(AuthorizeReleaseV1.TYPE, AuthorizeReleaseV1.VERSION, f.campaign(), version,
                new AuthorizeReleaseV1(f.campaign(), submission, null, "TIMER_C", 65_000, Instant.now(), version));
        PaymentReleaseAuthorizedV1 authorized = heard(PaymentReleaseAuthorizedV1.TYPE, PaymentReleaseAuthorizedV1.class, f);
        assertThat(authorized.amountCents()).isEqualTo(65_000);
        assertThat(authorized.feeCents()).isEqualTo(9_750);

        // The payout worker re-checks with campaign (over HTTP) just before it dispatches, then the simulated provider confirms.
        assertThat(payouts.processPendingPayouts()).isEqualTo(1);
        PaymentPayoutConfirmedV1 confirmed = heard(PaymentPayoutConfirmedV1.TYPE, PaymentPayoutConfirmedV1.class, f);
        assertThat(confirmed.creatorNetCents()).isEqualTo(55_250);
        PaymentEscrowReleasedV1 released = heard(PaymentEscrowReleasedV1.TYPE, PaymentEscrowReleasedV1.class, f);
        assertThat(released.feeCents()).isEqualTo(9_750);
        assertThat(escrow(f)).isEqualTo("RELEASED");

        quiet();
        String before = snapshot(f);
        // The relay crashed after the broker's confirms and before it marked the rows: it publishes all of them again.
        jdbc.update("UPDATE outbox SET published_at = NULL");
        until(() -> count("SELECT count(*) FROM outbox WHERE published_at IS NULL") == 0, "the relay republishes");
        quiet();
        assertThat(snapshot(f)).isEqualTo(before);
        assertThat(deadLetters()).isEmpty();
    }

    @Test
    void aStaleReleaseCommandIsAcknowledgedAndDropped() {
        Fixture f = fixture();
        heldEscrow(f, 20_000);
        long escrow = jdbc.queryForObject("SELECT id FROM escrow_payment WHERE campaign_id = ?", Long.class, f.campaign());
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, f.campaign());
        jdbc.update("UPDATE escrow_payment SET last_campaign_version = 5 WHERE id = ?", escrow);

        send(AuthorizeReleaseV1.TYPE, AuthorizeReleaseV1.VERSION, f.campaign(), 3,
                new AuthorizeReleaseV1(f.campaign(), submission, null, "TIMER_C", 20_000, Instant.now(), 3));

        String staleAudit = "SELECT count(*) FROM audit_log WHERE action = 'PAYMENT_COMMAND_STALE' AND entity_id = ?";
        until(() -> count(staleAudit, escrow) == 1, "payment audits the stale command");
        quiet();
        assertThat(count("SELECT count(*) FROM escrow_release_operation WHERE escrow_id = ?", escrow)).isZero();
        assertThat(count(staleAudit, escrow)).isEqualTo(1);
        assertThat(deadLetters()).isEmpty();
    }

    // ---- every refund reason campaign sends is executed by payment's handler ------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"CANCELLED_BEFORE_WORK", "NO_PROOF_BY_DEADLINE", "REMOVED_BY_ADMIN"})
    void aRefundCommandOfEachReasonIsExecutedOnceAndConfirmedOverTheBroker(String reason) throws Exception {
        listenAsCampaign();
        Fixture f = fixture();
        heldEscrow(f, 20_000);
        long version = 7;

        send(RefundEscrowV1.TYPE, RefundEscrowV1.VERSION, f.campaign(), version,
                new RefundEscrowV1(f.campaign(), reason, 20_000, null, version));
        String operations = " FROM escrow_refund_operation r JOIN escrow_payment e ON e.id = r.escrow_id "
                + "WHERE e.campaign_id = ?";
        until(() -> count("SELECT count(*)" + operations + " AND r.status = 'AUTHORIZED'", f.campaign()) == 1,
                "payment authorizes the refund");
        assertThat(escrow(f)).isEqualTo("HELD");
        long operation = jdbc.queryForObject("SELECT r.id" + operations, Long.class, f.campaign());
        assertThat(settlements.processRefund(operation)).isTrue();
        assertThat(count("SELECT count(*)" + operations + " AND r.status = 'CONFIRMED'", f.campaign())).isEqualTo(1);
        PaymentEscrowRefundedV1 refunded = heard(PaymentEscrowRefundedV1.TYPE, PaymentEscrowRefundedV1.class, f);
        assertThat(refunded.reason()).isEqualTo(reason);
        assertThat(refunded.refundedCents()).isEqualTo(20_000);
        assertThat(escrow(f)).isEqualTo("REFUNDED");
        assertThat(count("SELECT count(*) FROM payment_transaction t JOIN escrow_payment e ON t.escrow_id = e.id "
                + "WHERE e.campaign_id = ? AND t.type = 'REFUND'", f.campaign())).isEqualTo(1);

        // The same command again (a replay from the broker) moves no money a second time.
        quiet();
        String commandId = jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = ? AND aggregate_id = ?",
                String.class, RefundEscrowV1.TYPE, Long.toString(f.campaign()));
        jdbc.update("UPDATE outbox SET published_at = NULL WHERE message_id = ?::uuid", commandId);
        until(() -> count("SELECT count(*) FROM outbox WHERE published_at IS NULL") == 0, "the relay republishes it");
        quiet();
        assertThat(count("SELECT count(*) FROM payment_transaction t JOIN escrow_payment e ON t.escrow_id = e.id "
                + "WHERE e.campaign_id = ? AND t.type = 'REFUND'", f.campaign())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox WHERE type = 'payment.escrow-refunded' AND aggregate_id = "
                + "(SELECT id::text FROM escrow_payment WHERE campaign_id = ?)", f.campaign())).isEqualTo(1);
        assertThat(deadLetters()).isEmpty();
    }

    @Test
    void aRefundWithAReasonPaymentDoesNotKnowIsRejectedAndTheEscrowStaysHeld() throws Exception {
        listenAsCampaign();
        Fixture f = fixture();
        heldEscrow(f, 20_000);

        send(RefundEscrowV1.TYPE, RefundEscrowV1.VERSION, f.campaign(), 3,
                new RefundEscrowV1(f.campaign(), "BECAUSE_I_SAID_SO", 20_000, null, 3));
        PaymentCommandRejectedV1 rejected = heard(PaymentCommandRejectedV1.TYPE, PaymentCommandRejectedV1.class, f);
        assertThat(rejected.reason()).isEqualTo("UNSUPPORTED_REFUND_REASON");
        assertThat(escrow(f)).isEqualTo("HELD");
        quiet();
        assertThat(deadLetters()).isEmpty();
    }

    // ---- freeze and settle a dispute ----------------------------------------------------------------------------------

    @Test
    void aFreezeAndAZeroPercentSettlementAreExecutedAndTheRefundJobReturnsTheMoney() throws Exception {
        listenAsCampaign();
        Fixture f = fixture();
        heldEscrow(f, 20_000);
        long dispute = jdbc.queryForObject("INSERT INTO dispute (campaign_id, origin, evidence_deadline) "
                + "VALUES (?, 'REJECTION', now() + interval '3 days') RETURNING id", Long.class, f.campaign());

        send(FreezeEscrowV1.TYPE, FreezeEscrowV1.VERSION, f.campaign(), 4,
                new FreezeEscrowV1(f.campaign(), "REJECTION", dispute, null, 4));
        PaymentEscrowFrozenV1 frozen = heard(PaymentEscrowFrozenV1.TYPE, PaymentEscrowFrozenV1.class, f);
        assertThat(frozen.campaignVersion()).isEqualTo(4);
        assertThat(escrow(f)).isEqualTo("FROZEN");

        jdbc.update("UPDATE dispute SET status = 'DECIDED', creator_share_percent = 0, decided_by = ?, "
                + "decided_at = now() WHERE id = ?", f.admin(), dispute);
        send(SettleDisputeV1.TYPE, SettleDisputeV1.VERSION, f.campaign(), 5,
                new SettleDisputeV1(f.campaign(), dispute, 0, f.admin(), Instant.now(), 5));
        until(() -> count("SELECT count(*) FROM escrow_dispute_settlement WHERE dispute_id = " + dispute) == 1,
                "payment executes the decision");
        // 0% pays the creator nothing: the whole escrow goes back to the brand through the refund job.
        assertThat(count("SELECT count(*) FROM escrow_release_operation WHERE escrow_id IN "
                + "(SELECT id FROM escrow_payment WHERE campaign_id = ?)", f.campaign())).isZero();
        assertThat(settlements.processPendingRefunds()).isEqualTo(1);
        PaymentDisputeSettledV1 settled = heard(PaymentDisputeSettledV1.TYPE, PaymentDisputeSettledV1.class, f);
        assertThat(settled.refundedCents()).isEqualTo(20_000);
        assertThat(escrow(f)).isEqualTo("REFUNDED");
        quiet();
        assertThat(deadLetters()).isEmpty();
    }

    // ---- one consumer per queue ---------------------------------------------------------------------------------------

    @Test
    void thePaymentQueuesHaveExactlyOneConsumerEach() throws Exception {
        until(() -> consumersOf("payment.commands") == 1 && consumersOf("payment.events-in") == 1,
                "payment's listeners are attached");
        assertThat(consumersOf("payment.commands")).isEqualTo(1);
        assertThat(consumersOf("payment.events-in")).isEqualTo(1);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    /** Campaign's side of the broker: a queue that hears what payment publishes on the events exchange. */
    private void listenAsCampaign() {
        Queue queue = new Queue(CAMPAIGN_SIDE_QUEUE, true, false, false); // RabbitMQ 4 refuses transient shared queues
        admin.declareQueue(queue);
        Binding binding = BindingBuilder.bind(queue).to(new TopicExchange(Exchanges.EVENTS)).with("payment.#");
        admin.declareBinding(binding);
        while (amqp.receive(CAMPAIGN_SIDE_QUEUE) != null) {
            // start every test from an empty queue
        }
        heard.clear();
    }

    private final List<byte[]> heard = new ArrayList<>();

    /** Waits until payment published an event of this type for this campaign, and returns its payload. */
    private <T> T heard(String type, Class<T> payloadType, Fixture f) {
        long[] found = {-1};
        until(() -> {
            var message = amqp.receive(CAMPAIGN_SIDE_QUEUE, 200);
            if (message != null) {
                heard.add(message.getBody());
            }
            for (int i = 0; i < heard.size(); i++) {
                var envelope = codec.decode(heard.get(i), Map.class);
                if (envelope.type().equals(type)
                        && ((Number) envelope.payload().get("campaignId")).longValue() == f.campaign()) {
                    found[0] = i;
                    return true;
                }
            }
            return false;
        }, "campaign hears " + type);
        return codec.decode(heard.remove((int) found[0]), payloadType).payload();
    }

    /** Campaign decides: it writes the command to the shared outbox in one transaction, and the relay publishes it. */
    private void send(String type, int version, long campaign, long campaignVersion, Object command) {
        tx.executeWithoutResult(s -> outbox.write(type, version, "campaign", Long.toString(campaign), campaignVersion,
                command));
    }

    private void heldEscrow(Fixture f, long amount) {
        long escrow = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, "
                + "status, held_at) VALUES (?, ?, ?, 'DEMO', 'HELD', now()) RETURNING id", Long.class, f.campaign(),
                f.creator(), amount);
        long charge = jdbc.queryForObject("INSERT INTO payment_transaction (escrow_id, type, status, amount_cents, "
                + "provider_ref, activation_outcome) VALUES (?, 'CHARGE', 'SUCCEEDED', ?, ?, 'ACTIVATED') RETURNING id",
                Long.class, escrow, amount, "demo:" + UUID.randomUUID());
        jdbc.update("UPDATE campaign SET activated_charge_txn_id = ? WHERE id = ?", charge, f.campaign());
    }

    /** Waits until the relay and the payment queues are idle (the campaign-side test queue is not payment's). */
    private void quiet() {
        until(this::idle, "the relay and the queues are quiet");
        until(this::idle, "the replies are delivered too");
    }

    private boolean idle() {
        // The notification service does not run here either: payment only declares its queue, which fills up.
        return count("SELECT count(*) FROM outbox WHERE published_at IS NULL") == 0
                && queueDepths().entrySet().stream().filter(e -> !e.getKey().equals(CAMPAIGN_SIDE_QUEUE)
                                && !e.getKey().equals(NOTIFICATION_EVENTS_QUEUE))
                        .allMatch(e -> e.getValue() == 0);
    }

    /** Waits until the hold of this campaign is in the notification service's queue, and returns it. */
    private PaymentEscrowHeldV1 waitingForNotification(Fixture f) {
        List<PaymentEscrowHeldV1> found = new ArrayList<>();
        until(() -> {
            var message = amqp.receive(NOTIFICATION_EVENTS_QUEUE, 200);
            if (message != null && PaymentEscrowHeldV1.TYPE.equals(message.getMessageProperties().getType())) {
                var held = codec.decode(message.getBody(), PaymentEscrowHeldV1.class).payload();
                if (held.campaignId() == f.campaign()) {
                    found.add(held);
                }
            }
            return !found.isEmpty();
        }, "the notification queue holds the hold");
        return found.get(0);
    }

    private Map<String, Integer> queueDepths() {
        try {
            var result = rabbit.execInContainer("rabbitmqctl", "list_queues", "-q", "name", "messages");
            Map<String, Integer> depths = new HashMap<>();
            for (String line : result.getStdout().split("\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length == 2 && parts[1].matches("\\d+")) {
                    depths.put(parts[0], Integer.parseInt(parts[1]));
                }
            }
            return depths;
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private int consumersOf(String queue) {
        try {
            var result = rabbit.execInContainer("rabbitmqctl", "list_queues", "-q", "name", "consumers");
            for (String line : result.getStdout().split("\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length == 2 && parts[0].equals(queue) && parts[1].matches("\\d+")) {
                    return Integer.parseInt(parts[1]);
                }
            }
            return 0;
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
        out.append(jdbc.queryForList("SELECT status, amount_cents, fee_cents, creator_net_cents, last_campaign_version "
                + "FROM escrow_payment WHERE campaign_id = ?", f.campaign())).append('\n');
        out.append(jdbc.queryForList("SELECT status, dispatch_attempts, query_attempts FROM escrow_release_operation "
                + "WHERE escrow_id IN (SELECT id FROM escrow_payment WHERE campaign_id = ?)", f.campaign())).append('\n');
        for (String table : List.of("audit_log", "outbox", "inbox", "notification", "payment_transaction",
                "escrow_release_operation")) {
            out.append(table).append('=').append(count("SELECT count(*) FROM " + table)).append('\n');
        }
        return out.toString();
    }

    private static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("timed out waiting until " + what);
            }
            java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
    }

    private String escrow(Fixture f) {
        List<String> found = jdbc.queryForList("SELECT status FROM escrow_payment WHERE campaign_id = ?", String.class,
                f.campaign());
        return found.isEmpty() ? null : found.get(0);
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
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
        return new Fixture(brand, creator, campaign, user("ADMIN"));
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long creator, long campaign, long admin) {
    }

    // ---- campaign, as payment sees it: the internal REST contract ---------------------------------------------------

    private static void answerAsCampaign(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!INTERNAL_KEY.equals(exchange.getRequestHeaders().getFirst(InternalCampaignsV1.KEY_HEADER))) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            Matcher path = CAMPAIGN_PATH.matcher(exchange.getRequestURI().getPath());
            CampaignState state = path.matches() ? CAMPAIGNS.get(Long.parseLong(path.group(1))) : null;
            if (state == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            long id = Long.parseLong(path.group(1));
            Object body = switch (path.group(2)) {
                case "payability" -> new InternalCampaignsV1.Payability(true, state.status(), state.agreedCents(),
                        Instant.now().plus(Duration.ofDays(1)), state.brandId(), state.creatorId(), "Broker",
                        state.version());
                case "activation" -> {
                    CAMPAIGNS.put(id, state.with("ACTIVE", state.version() + 1));
                    yield new InternalCampaignsV1.ActivationResult("ACTIVATED", null, "ACTIVE", state.version() + 1);
                }
                case "release-authorization" -> new InternalCampaignsV1.ReleaseAuthorization(state.releaseAuthorized(),
                        "TIMER_C", state.submissionId(), state.reviewId(), state.creatorId(), state.agreedCents(),
                        state.version(), state.disputeId(), state.sharePercent());
                case "proof-context" -> new InternalCampaignsV1.ProofContext(id, "Broker", state.status(),
                        state.brandId(), state.creatorId(), 1, null, false);
                default -> null;
            };
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            byte[] bytes = JSON.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
