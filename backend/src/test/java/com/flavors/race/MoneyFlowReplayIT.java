package com.flavors.race;

import static org.assertj.core.api.Assertions.assertThat;
import static com.flavors.support.CampaignReviewApiAssertions.assertBrandHasNoAccess;
import static com.flavors.support.CampaignReviewApiAssertions.assertDuplicateCannotChangeReview;
import static com.flavors.support.CampaignReviewApiAssertions.assertEligibleAndSubmit;
import static com.flavors.support.CampaignReviewApiAssertions.assertIneligible;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.service.PaymentWindowService;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.campaign.service.impl.EscrowReleaseDeadlineJob;
import com.flavors.contracts.events.v1.ProofSubmissionSubmittedV1;
import com.flavors.payment.provider.ProviderPaymentStatus;
import com.flavors.payment.provider.SimulatedPaymentProvider;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.payment.service.PaymentService;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.platform.messaging.testing.ContractCatalog;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * EEC-95 P2c, duplicated, replayed and out-of-order messages across the whole money flow (design R10, R11, R13, R14;
 * tests T13, T14 as far as the commands that exist go, T16 and T10).
 *
 * <p>Each test runs a real saga from the first click to its end through the real services (campaign, payment, the outbox,
 * the consumers and their inboxes; the broker is {@code InProcessBus}), records the state of everything it touched, and
 * then makes the broker misbehave in the two ways the design relies on the inbox for:
 * <ul>
 *   <li><b>outbox replay</b>: the relay crashed after publishing and publishes the same rows again, so every message that
 *       was ever delivered is delivered once more, in the order it was written;</li>
 *   <li><b>out of order</b>: the same messages once more, newest first, so every command and event arrives after the
 *       state that a later message already produced.</li>
 * </ul>
 * Nothing may change: not a status, a version, an amount, an audit row, a notification, an outbox row or an inbox row, and
 * nothing may reach the dead-letter queue.
 */
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.payout.mode=simulated", "flavors.payment.deadline-expiration-cron=-"})
@AutoConfigureMockMvc
class MoneyFlowReplayIT {

    @Autowired PaymentService payments;
    @Autowired PaymentWindowService timerB;
    @Autowired SimulatedPaymentProvider simulated;
    @Autowired ProofReviewService reviews;
    @Autowired EscrowPayoutService payouts;
    @Autowired EscrowReleaseDeadlineJob timerC;
    @Autowired InProcessBus bus;
    @Autowired OutboxWriter outbox;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    @Test // T13, T16: pay, submit, approve, pay out, complete; then every message again, in order and newest first
    void aCompletedSagaIsNotChangedByReplayingEveryMessageInOrderOrNewestFirst() throws Exception {
        Fixture f = fixture();
        pay(f);
        assertThat(campaign(f, "status")).isEqualTo("ACTIVE");
        assertThat(escrow(f, "status")).isEqualTo("HELD");

        submitProof(f);
        assertThat(campaign(f, "status")).isEqualTo("PROOF_SUBMITTED");

        reviews.review(f.brand(), f.campaign(), f.submission(), new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
        bus.drain();
        assertThat(operationStatus(f)).isEqualTo("AUTHORIZED");
        assertIneligible(mvc, f.brand(), f.campaign());

        assertThat(payouts.processPendingPayouts()).isEqualTo(1);
        bus.drain();
        assertThat(campaign(f, "status")).isEqualTo("COMPLETED");
        assertThat(campaign(f, "money_outcome")).isEqualTo("RELEASED");
        assertThat(escrow(f, "status")).isEqualTo("RELEASED");
        assertThat(operationStatus(f)).isEqualTo("CONFIRMED");

        assertReplayChangesNothing(f);
        long otherBrand = user("BRAND");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Other Brand', 'K', '1')",
                otherBrand);
        assertBrandHasNoAccess(mvc, otherBrand, f.campaign());
        assertEligibleAndSubmit(mvc, f.brand(), f.campaign());
        assertDuplicateCannotChangeReview(mvc, f.brand(), f.campaign());
    }

    @Test // T10, T13, T14: pay, submit, reject (dispute opens, freeze), Timer C passes, replay: still frozen, nothing authorized
    void aRejectedProofKeepsTheEscrowFrozenThroughTimerCAndReplays() {
        Fixture f = fixture();
        pay(f);
        submitProof(f);

        reviews.review(f.brand(), f.campaign(), f.submission(),
                new ProofReviewRequest(ProofReviewDecision.REJECTED, "The burger never appears"));
        bus.drain();
        assertThat(escrow(f, "status")).isEqualTo("FROZEN");

        // Timer C finds the deadline long past: a rejection exists, so it must not authorize anything.
        jdbc.update("UPDATE campaign SET proof_review_deadline = now() - interval '1 day' WHERE id = ?", f.campaign());
        timerC.authorizeOverdueReleases();
        bus.drain();

        assertThat(escrow(f, "status")).isEqualTo("FROZEN");
        // T10 in full (EEC-54): the rejection left the campaign DISPUTED with an open dispute, and Timer C changed nothing.
        assertThat(campaign(f, "status")).isEqualTo("DISPUTED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dispute WHERE campaign_id = ? AND origin = 'REJECTION' "
                + "AND status = 'OPEN'", Integer.class, f.campaign())).isEqualTo(1);
        assertThat(campaign(f, "release_authorized_at")).isNull();
        assertThat(messages("payment.cmd.authorize-release", f)).isZero();
        assertThat(messages("payment.cmd.freeze-escrow", f)).isEqualTo(1);
        assertThat(operationStatus(f)).isNull();

        assertReplayChangesNothing(f);
    }

    @Test // T13: Timer B expiry of an unpaid campaign, then a late paid callback, then replay
    void anExpiredCampaignWithALateChargeIsNotChangedByReplay() {
        Fixture f = fixture();
        payments.startPayment(f.brand(), f.campaign(), UUID.randomUUID().toString());
        String reference = reference(f);
        jdbc.update("UPDATE campaign SET payment_deadline = now() - interval '1 minute' WHERE id = ?", f.campaign());
        timerB.expireOverduePayments();
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        payments.reconcile(reference);
        bus.drain();

        assertThat(campaign(f, "status")).isEqualTo("EXPIRED");
        assertThat(escrow(f, "status")).isEqualTo("PENDING");

        assertReplayChangesNothing(f);
    }

    // ---- the replay ------------------------------------------------------------------------------------------------

    private void assertReplayChangesNothing(Fixture f) {
        assertEveryWrittenMessageHonoursItsContract();
        String before = snapshot(f);
        List<String> ids = deliveredIds();
        assertThat(ids).isNotEmpty();

        for (String id : ids) { // the relay publishes every row again, in the order it wrote them
            bus.redeliver(id);
        }
        bus.drain();
        assertThat(snapshot(f)).as("after replaying %d messages in order", ids.size()).isEqualTo(before);

        List<String> newestFirst = new ArrayList<>(ids);
        Collections.reverse(newestFirst);
        for (String id : newestFirst) { // and once more with every message arriving after the ones that followed it
            bus.redeliver(id);
        }
        bus.drain();
        assertThat(snapshot(f)).as("after replaying %d messages newest first", ids.size()).isEqualTo(before);
        assertThat(bus.deadLetters()).isEmpty();
        assertThat(bus.parked()).isEmpty();
    }

    /**
     * Producer-side contract check on real producers: every row the services wrote to their outbox is a known v1 message
     * of the right version, its payload has exactly the fields of the contract record (none missing, none extra), and a
     * strict consumer can read it. The frozen shape of each record is in {@code libs/platform} (ContractCompatibilityTest).
     */
    private void assertEveryWrittenMessageHonoursItsContract() {
        JsonMapper strict = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES).build();
        List<java.util.Map<String, Object>> rows = jdbc.queryForList("SELECT type, version, payload::text AS payload "
                + "FROM outbox ORDER BY seq");
        assertThat(rows).isNotEmpty();
        Set<String> seen = new LinkedHashSet<>();
        for (var row : rows) {
            String type = (String) row.get("type");
            ContractCatalog.Entry contract = ContractCatalog.forType(type);
            assertThat(row.get("version")).as("schema version of " + type).isEqualTo(contract.version());
            JsonNode payload = strict.readTree((String) row.get("payload"));
            ContractCatalog.assertExactShape(payload, contract.type());
            assertThat(strict.treeToValue(payload, contract.type())).as(type).isNotNull();
            seen.add(type);
        }
        // The flows exercised the money messages for real, not an empty outbox.
        assertThat(seen).contains("campaign.activated", "payment.escrow-held");
    }

    private List<String> deliveredIds() {
        Set<String> ids = new LinkedHashSet<>();
        bus.delivered().forEach(m -> ids.add(m.getMessageProperties().getMessageId()));
        return List.copyOf(ids);
    }

    /** Everything a duplicate could touch: the three aggregates and the size of every table that records effects. */
    private String snapshot(Fixture f) {
        StringBuilder out = new StringBuilder();
        out.append(jdbc.queryForList("SELECT status, state_version, activated_charge_txn_id, release_authorized_at, "
                + "release_source, release_review_id, release_submission_id, current_submission_id, money_outcome "
                + "FROM campaign WHERE id = ?", f.campaign())).append('\n');
        out.append(jdbc.queryForList("SELECT status, amount_cents, fee_cents, creator_net_cents, refunded_cents, "
                + "last_campaign_version, held_at, released_at FROM escrow_payment WHERE campaign_id = ?", f.campaign()))
                .append('\n');
        out.append(jdbc.queryForList("SELECT status, authorization_source, original_amount_cents, fee_cents, "
                + "creator_net_cents, dispatch_attempts, query_attempts FROM escrow_release_operation WHERE escrow_id IN "
                + "(SELECT id FROM escrow_payment WHERE campaign_id = ?)", f.campaign())).append('\n');
        out.append(jdbc.queryForList("SELECT charge_transaction_id, reason, status, amount_cents, attempts "
                + "FROM escrow_refund_operation WHERE escrow_id IN "
                + "(SELECT id FROM escrow_payment WHERE campaign_id = ?) ORDER BY id", f.campaign())).append('\n');
        out.append(jdbc.queryForList("SELECT type, status, amount_cents, activation_outcome, activation_refused_reason "
                + "FROM payment_transaction WHERE escrow_id IN (SELECT id FROM escrow_payment WHERE campaign_id = ?) "
                + "ORDER BY id", f.campaign())).append('\n');
        for (String table : List.of("audit_log", "outbox", "inbox", "notification", "payment_transaction",
                "escrow_release_operation", "escrow_refund_operation", "proof_review", "idempotency_key")) {
            out.append(table).append('=').append(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class))
                    .append('\n');
        }
        return out.toString();
    }

    // ---- driving the saga --------------------------------------------------------------------------------------------

    private void pay(Fixture f) {
        payments.startPayment(f.brand(), f.campaign(), UUID.randomUUID().toString());
        String reference = reference(f);
        simulated.setOutcome(reference, ProviderPaymentStatus.PAID);
        payments.reconcile(reference);
        bus.drain();
    }

    /** The creator's final submit as proof announces it; campaign decides under its lock (saga S2). */
    private void submitProof(Fixture f) {
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, f.campaign());
        f.submissionHolder[0] = submission;
        tx.executeWithoutResult(s -> outbox.write(ProofSubmissionSubmittedV1.TYPE, 1, "proof_submission",
                String.valueOf(submission), null,
                new ProofSubmissionSubmittedV1(f.campaign(), submission, 1, f.creator(), Instant.now())));
        bus.drain();
    }

    private String reference(Fixture f) {
        return jdbc.queryForObject("""
                SELECT t.provider_ref FROM payment_transaction t JOIN escrow_payment e ON t.escrow_id = e.id
                WHERE e.campaign_id = ? ORDER BY t.id LIMIT 1
                """, String.class, f.campaign());
    }

    private Object campaign(Fixture f, String column) {
        return jdbc.queryForList("SELECT " + column + " FROM campaign WHERE id = ?", f.campaign()).get(0).get(column);
    }

    private Object escrow(Fixture f, String column) {
        return jdbc.queryForList("SELECT " + column + " FROM escrow_payment WHERE campaign_id = ?", f.campaign())
                .get(0).get(column);
    }

    private String operationStatus(Fixture f) {
        List<String> found = jdbc.queryForList("SELECT status FROM escrow_release_operation WHERE escrow_id IN "
                + "(SELECT id FROM escrow_payment WHERE campaign_id = ?)", String.class, f.campaign());
        return found.isEmpty() ? null : found.get(0);
    }

    private int messages(String type, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                Integer.class, type, Long.toString(f.campaign()));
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
                VALUES (?, ?, 'Replay', 'AWAITING_PAYMENT', 50000, 65000, current_date - 1, current_date + 10,
                        now() - interval '2 days', now() - interval '1 day', now() + interval '2 days')
                RETURNING id
                """, Long.class, brand, creator);
        return new Fixture(brand, creator, campaign, new long[1]);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long creator, long campaign, long[] submissionHolder) {
        long submission() {
            return submissionHolder[0];
        }
    }
}
