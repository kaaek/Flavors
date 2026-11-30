package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.exception.CampaignResponseStateException;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentFacade;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.dto.EscrowResponse;
import com.flavors.payment.dto.PaymentResult;
import com.flavors.payment.mapper.EscrowMapper;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.provider.PayoutProvider;
import com.flavors.payment.provider.PayoutRequest;
import com.flavors.payment.provider.PayoutResult;
import com.flavors.payment.provider.SimulatedPaymentProvider;
import com.flavors.payment.provider.SimulatedPayoutProvider;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowRefundOperationRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.payment.service.PaymentService;
import com.flavors.service.IdempotencyService;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.repository.NotificationRepository;
import com.flavors.service.AuditLogger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionOperations;

/**
 * EEC-95 P2c, the hazards of moving payment's ownership from the monolith to its own deployment (docs/Microservices-Payment.md,
 * "Coordinated cutover"). While the rollout runs, two payment owners can exist at once against one database: the old one
 * (the monolith) and the new one (the payment service). Each test builds both from the real classes, with the state that
 * does not travel between processes kept separate: the demo gateway's checkouts and the simulated payout ledger are in
 * memory, so each owner has its own.
 *
 * <p>What the tests prove, and what the cutover must therefore do (the checklist is in docs/EEC-95-race-tests.md):
 * <ul>
 *   <li>no double charge and no double hold, whichever owner confirms a charge, even both at once;</li>
 *   <li>no double payout: a payout claim held by the old owner is not taken over while its lease is live, and the new owner
 *       only <em>asks the provider</em> afterwards, never sends again; a provider that has no memory of the transfer leaves
 *       the payout flagged for review instead of re-sending it;</li>
 *   <li>nothing is silently lost: an open demo checkout that only the old process knows stays pending and visible to the
 *       drain query, and a payout that cannot be confirmed by the new owner stays visible too, so the cutover drains them
 *       first;</li>
 *   <li>the notification written with the hold is written once, however often the event repeats;</li>
 *   <li>campaign's read of the escrow through {@code PaymentFacade} says the same as payment's own escrow read.</li>
 * </ul>
 */
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.payout.mode=disabled", "flavors.payout.processing-cron=-",
        "flavors.payment.deadline-expiration-cron=-"})
class CutoverHazardsIT {

    /** The drain checks of the cutover runbook: both must return no rows before ownership changes. */
    static final String OPEN_DEMO_CHECKOUTS = "SELECT provider_ref FROM payment_transaction "
            + "WHERE type = 'CHARGE' AND status = 'PENDING' AND provider_ref LIKE 'demo:%'";
    static final String UNFINISHED_PAYOUTS = "SELECT id FROM escrow_release_operation WHERE status <> 'CONFIRMED'";

    @Autowired @Qualifier("campaignFacadeImpl") CampaignFacade campaigns;
    @Autowired EscrowPaymentRepository escrows;
    @Autowired PaymentTransactionRepository transactions;
    @Autowired EscrowReleaseOperationRepository releases;
    @Autowired NotificationRepository notifications;
    @Autowired AuditLogger audit;
    @Autowired IdempotencyService idempotency;
    @Autowired TransactionOperations txOps;
    @Autowired EscrowMapper mapper;
    @Autowired OutboxWriter outbox;
    @Autowired PayoutProvider beanPayoutProvider;
    @Autowired PaymentService payments;
    @Autowired PaymentFacade facade;
    @Autowired ProofReviewService reviews;
    @Autowired InProcessBus bus;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    // ---- in-flight demo checkouts --------------------------------------------------------------------------------------

    @Test
    void anOpenDemoCheckoutOnlyTheOldOwnerKnowsStaysPendingForTheNewOwnerAndIsHeldOnceAfterItIsReopened() {
        Accepted f = awaitingPayment();
        DemoPaymentProvider oldMemory = demo();
        DemoPaymentProvider newMemory = demo();
        PaymentServiceImpl oldOwner = owner(oldMemory);
        PaymentServiceImpl newOwner = owner(newMemory);

        oldOwner.startPayment(f.brand(), f.campaign(), key());
        String reference = reference(f);
        oldMemory.submitTestCard(reference, DemoPaymentProvider.APPROVED_CARD); // the payer paid; only the old process knows

        // The new owner cannot see it: pending, not failed, not held, nothing charged twice. The drain query shows it.
        PaymentResult unseen = newOwner.reconcile(reference).orElseThrow();
        assertThat(unseen.status().name()).isEqualTo("PENDING");
        assertThat(escrow(f)).isEqualTo("PENDING");
        assertThat(charges(f)).isEqualTo(1);
        assertThat(jdbc.queryForList(OPEN_DEMO_CHECKOUTS, String.class)).contains(reference);

        // The payer clicks Pay again at the new owner: the same charge and the same reference are reopened, never a second.
        newOwner.startPayment(f.brand(), f.campaign(), key());
        assertThat(charges(f)).isEqualTo(1);
        assertThat(reference(f)).isEqualTo(reference);
        assertThat(newMemory.hasCheckout(reference)).isTrue();
        newMemory.submitTestCard(reference, DemoPaymentProvider.APPROVED_CARD);

        // And now both owners (the old one has not been stopped yet) see the charge as paid: one hold in all.
        newOwner.reconcile(reference);
        oldOwner.reconcile(reference);
        bus.drain();

        assertThat(escrow(f)).isEqualTo("HELD");
        assertThat(campaign(f)).isEqualTo("ACTIVE");
        assertThat(charges(f)).isEqualTo(1);
        assertThat(audits("ESCROW_HELD", f)).isEqualTo(1);
        assertThat(notifications(f, "ESCROW_HELD")).isEqualTo(2);
        assertThat(jdbc.queryForList(OPEN_DEMO_CHECKOUTS, String.class)).doesNotContain(reference);
    }

    @Test
    void bothOwnersConfirmingTheSameChargeAtTheSameInstantHoldItOnce() throws Exception {
        Accepted f = awaitingPayment();
        DemoPaymentProvider oldMemory = demo();
        DemoPaymentProvider newMemory = demo();
        PaymentServiceImpl oldOwner = owner(oldMemory);
        PaymentServiceImpl newOwner = owner(newMemory);
        oldOwner.startPayment(f.brand(), f.campaign(), key());
        String reference = reference(f);
        newOwner.startPayment(f.brand(), f.campaign(), key()); // registers the checkout in the new owner's memory too
        oldMemory.submitTestCard(reference, DemoPaymentProvider.APPROVED_CARD);
        newMemory.submitTestCard(reference, DemoPaymentProvider.APPROVED_CARD);

        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Object>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            PaymentServiceImpl owner = i % 2 == 0 ? oldOwner : newOwner;
            calls.add(CompletableFuture.supplyAsync(() -> {
                await(start);
                return owner.reconcile(reference);
            }));
        }
        start.countDown();
        for (var call : calls) {
            call.get(30, TimeUnit.SECONDS);
        }
        bus.drain();

        assertThat(escrow(f)).isEqualTo("HELD");
        assertThat(charges(f)).isEqualTo(1);
        assertThat(audits("ESCROW_HELD", f)).isEqualTo(1);
        assertThat(audits("CAMPAIGN_ACTIVATED", f)).isEqualTo(1);
        assertThat(notifications(f, "ESCROW_HELD")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.escrow-held' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()))).isEqualTo(1);
    }

    @Test
    void anOwnerConfiguredWithAnotherProviderRefusesToContinueADemoAttemptAndChangesNothing() {
        Accepted f = awaitingPayment();
        owner(demo()).startPayment(f.brand(), f.campaign(), key());
        String reference = reference(f);
        PaymentServiceImpl wrongConfig = owner(new SimulatedPaymentProvider()); // WHISH_MODE differs between the owners

        assertThatThrownBy(() -> wrongConfig.startPayment(f.brand(), f.campaign(), key()))
                .isInstanceOf(CampaignResponseStateException.class).hasMessageContaining("different provider");
        assertThat(wrongConfig.reconcile(reference).orElseThrow().status().name()).isEqualTo("PENDING");
        assertThat(charges(f)).isEqualTo(1);
        assertThat(escrow(f)).isEqualTo("PENDING");
    }

    // ---- outstanding payout leases ---------------------------------------------------------------------------------------

    /** A payout provider whose transfer is accepted and then the process dies before the answer is recorded. */
    static class DyingAfterAccept extends SimulatedPayoutProvider {
        static class ProcessDied extends Error {
        }

        final AtomicInteger submits = new AtomicInteger();

        @Override
        public PayoutResult submit(PayoutRequest request) {
            submits.incrementAndGet();
            super.submit(request);
            throw new ProcessDied();
        }
    }

    static class Counting extends SimulatedPayoutProvider {
        final AtomicInteger submits = new AtomicInteger();
        final AtomicInteger queries = new AtomicInteger();

        @Override
        public PayoutResult submit(PayoutRequest request) {
            submits.incrementAndGet();
            return super.submit(request);
        }

        @Override
        public PayoutResult query(PayoutRequest request, String reference) {
            queries.incrementAndGet();
            return super.query(request, reference);
        }
    }

    @Test
    void aPayoutClaimOfTheOldOwnerIsNotTakenOverWhileItsLeaseIsLiveAndTheNewOwnerOnlyAsksTheProviderAfterwards() {
        Release f = approvedRelease();
        DyingAfterAccept oldProvider = new DyingAfterAccept();
        EscrowPayoutServiceImpl oldOwner = payoutOwner(oldProvider, Clock.systemUTC());
        assertThatThrownBy(() -> oldOwner.processOperation(f.operation())).isInstanceOf(DyingAfterAccept.ProcessDied.class);
        assertThat(oldProvider.submits.get()).isEqualTo(1);
        assertThat(operationStatus(f)).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForList(UNFINISHED_PAYOUTS, Long.class)).contains(f.operation()); // the drain query sees it

        // The new owner starts while the lease is live: it does nothing at all.
        Counting newProvider = new Counting();
        EscrowPayoutServiceImpl newOwnerNow = payoutOwner(newProvider, Clock.systemUTC());
        assertThat(newOwnerNow.processOperation(f.operation())).isFalse();
        assertThat(newProvider.submits.get() + newProvider.queries.get()).isZero();

        // Once the lease has lapsed it asks the provider about the transfer (a query), and never sends it again. A provider
        // that remembers the key (a real one; here, the same ledger) confirms it: one payout, recorded once.
        Counting sharedLedger = new Counting();
        sharedLedger.submit(new PayoutRequest(operationKey(f), "simulated-creator:" + creator(f), 17_000, "USD"));
        sharedLedger.submits.set(0);
        EscrowPayoutServiceImpl newOwnerLater = payoutOwner(sharedLedger, afterTheLease());
        assertThat(newOwnerLater.processOperation(f.operation())).isTrue();
        bus.drain();

        assertThat(sharedLedger.submits.get()).isZero();
        assertThat(sharedLedger.queries.get()).isEqualTo(1);
        assertThat(operationStatus(f)).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT status FROM escrow_payment WHERE id = ?", String.class, f.escrow()))
                .isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign()))
                .isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.payout-confirmed' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()))).isEqualTo(1);
        assertThat(jdbc.queryForList(UNFINISHED_PAYOUTS, Long.class)).doesNotContain(f.operation());
    }

    @Test
    void aNewOwnerWhoseProviderHasNoMemoryOfTheTransferNeverSendsItAgainAndFlagsItForReview() {
        Release f = approvedRelease();
        DyingAfterAccept oldProvider = new DyingAfterAccept();
        assertThatThrownBy(() -> payoutOwner(oldProvider, Clock.systemUTC()).processOperation(f.operation()))
                .isInstanceOf(DyingAfterAccept.ProcessDied.class);

        Counting forgetful = new Counting(); // an in-memory simulator ledger does not travel between processes
        EscrowPayoutServiceImpl newOwner = payoutOwner(forgetful, afterTheLease());
        for (int run = 0; run < 11; run++) {
            jdbc.update("UPDATE escrow_release_operation SET next_attempt_at = NULL, "
                    + "lease_until = CASE WHEN lease_token IS NOT NULL THEN last_attempt_at + interval '1 microsecond' END "
                    + "WHERE id = ?", f.operation());
            newOwner.processOperation(f.operation());
        }

        assertThat(forgetful.submits.get()).as("money is never sent again on a question mark").isZero();
        assertThat(forgetful.queries.get()).isGreaterThanOrEqualTo(10);
        assertThat(operationStatus(f)).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT needs_review_at IS NOT NULL FROM escrow_release_operation WHERE id = ?",
                Boolean.class, f.operation())).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM escrow_payment WHERE id = ?", String.class, f.escrow()))
                .isEqualTo("HELD");
        assertThat(jdbc.queryForList(UNFINISHED_PAYOUTS, Long.class)).contains(f.operation()); // so the drain is not empty
    }

    @Test
    void aDrainedPayoutLeavesNothingForTheNewOwnerToDo() {
        Release f = approvedRelease();
        Counting oldProvider = new Counting();
        assertThat(payoutOwner(oldProvider, Clock.systemUTC()).processOperation(f.operation())).isTrue();
        bus.drain();
        assertThat(operationStatus(f)).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForList(UNFINISHED_PAYOUTS, Long.class)).doesNotContain(f.operation());

        Counting newProvider = new Counting();
        EscrowPayoutServiceImpl newOwner = payoutOwner(newProvider, afterTheLease());
        assertThat(newOwner.processPendingPayouts()).isZero();
        assertThat(newOwner.processOperation(f.operation())).isFalse();

        assertThat(newProvider.submits.get() + newProvider.queries.get()).isZero();
        assertThat(oldProvider.submits.get()).isEqualTo(1);
    }

    // ---- the escrow read: campaign through the facade versus payment ------------------------------------------------------

    @Test
    void campaignsReadOfTheEscrowThroughTheFacadeSaysWhatPaymentsOwnReadSaysInEveryState() {
        Accepted none = awaitingPayment();
        assertThat(facade.escrowStatus(none.campaign())).isEmpty();
        assertThat(facade.payoutStatus(none.campaign())).isEmpty();

        Accepted pending = awaitingPayment();
        PaymentServiceImpl owner = owner(demo());
        owner.startPayment(pending.brand(), pending.campaign(), key());
        assertParity(pending);

        Release held = approvedRelease(); // HELD, release AUTHORIZED
        assertParity(held.brand(), held.creator(), held.campaign(), EscrowStatus.HELD, PayoutStatus.AUTHORIZED);

        Release frozen = approvedRelease();
        jdbc.update("UPDATE escrow_payment SET status = 'FROZEN' WHERE id = ?", frozen.escrow());
        assertParity(frozen.brand(), frozen.creator(), frozen.campaign(), EscrowStatus.FROZEN, PayoutStatus.AUTHORIZED);

        Release released = approvedRelease();
        payoutOwner(new Counting(), Clock.systemUTC()).processOperation(released.operation());
        bus.drain();
        assertParity(released.brand(), released.creator(), released.campaign(), EscrowStatus.RELEASED,
                PayoutStatus.CONFIRMED);
    }

    // ---- the notification written with the hold -------------------------------------------------------------------------

    @Test
    void theHoldNotificationIsWrittenOnceWhateverRepairsAndRedeliveriesFollow() {
        Accepted f = awaitingPayment();
        DemoPaymentProvider memory = demo();
        PaymentServiceImpl owner = owner(memory);
        owner.startPayment(f.brand(), f.campaign(), key());
        String reference = reference(f);
        memory.submitTestCard(reference, DemoPaymentProvider.APPROVED_CARD);
        owner.reconcile(reference);
        bus.drain(); // campaign.activated reaches payment's repair consumer, which finds the hold already there

        for (String id : distinct(bus.delivered().stream().map(m -> m.getMessageProperties().getMessageId()).toList())) {
            bus.redeliver(id);
            bus.redeliver(id);
        }
        owner.reconcile(reference);
        payments.reconcile(reference);
        bus.drain();

        assertThat(notifications(f, "ESCROW_HELD")).isEqualTo(2); // one for the brand, one for the creator
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT user_id) FROM notification WHERE campaign_id = ? "
                + "AND type = 'ESCROW_HELD'", Integer.class, f.campaign())).isEqualTo(2);
        assertThat(audits("ESCROW_HELD", f)).isEqualTo(1);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------------

    private static List<String> distinct(List<String> ids) {
        return ids.stream().distinct().toList();
    }

    private void assertParity(Accepted f) {
        assertThat(facade.escrowStatus(f.campaign())).contains(EscrowStatus.PENDING);
        assertThat(facade.payoutStatus(f.campaign())).isEmpty();
        EscrowResponse brandView = payments.getEscrowForBrand(f.brand(), f.campaign());
        assertThat(brandView.status()).isEqualTo(EscrowStatus.PENDING);
        assertThat(brandView.payoutStatus()).isNull();
    }

    private void assertParity(long brand, long creator, long campaign, EscrowStatus escrow, PayoutStatus payout) {
        assertThat(facade.escrowStatus(campaign)).contains(escrow);
        assertThat(facade.payoutStatus(campaign)).contains(payout);
        for (EscrowResponse view : List.of(payments.getEscrowForBrand(brand, campaign),
                payments.getEscrowForCreator(creator, campaign))) {
            assertThat(view.status()).as("payment's read").isEqualTo(escrow);
            assertThat(view.payoutStatus()).as("payment's read of the payout").isEqualTo(payout);
        }
    }

    @Autowired EscrowRefundOperationRepository refundOperations;

    private PaymentServiceImpl owner(com.flavors.payment.provider.PaymentProvider provider) {
        return new PaymentServiceImpl(campaigns, escrows, transactions, notifications, audit, idempotency, provider, txOps,
                "http://localhost:8080", Clock.systemUTC(), mapper, beanPayoutProvider, outbox, refundOperations);
    }

    private EscrowPayoutServiceImpl payoutOwner(PayoutProvider provider, Clock clock) {
        return new EscrowPayoutServiceImpl(campaigns, escrows, releases, transactions, audit, notifications, outbox,
                provider, txOps, clock, null);
    }

    private static Clock afterTheLease() {
        return Clock.fixed(Instant.now().plus(Duration.ofMinutes(5)), ZoneOffset.UTC);
    }

    private static DemoPaymentProvider demo() {
        return new DemoPaymentProvider(new MockEnvironment());
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private String reference(Accepted f) {
        return jdbc.queryForObject("SELECT t.provider_ref FROM payment_transaction t JOIN escrow_payment e "
                + "ON t.escrow_id = e.id WHERE e.campaign_id = ? ORDER BY t.id LIMIT 1", String.class, f.campaign());
    }

    private int charges(Accepted f) {
        return jdbc.queryForObject("SELECT count(*) FROM payment_transaction t JOIN escrow_payment e ON t.escrow_id = e.id "
                + "WHERE e.campaign_id = ? AND t.type = 'CHARGE'", Integer.class, f.campaign());
    }

    private String escrow(Accepted f) {
        return jdbc.queryForObject("SELECT status FROM escrow_payment WHERE campaign_id = ?", String.class, f.campaign());
    }

    private String campaign(Accepted f) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign());
    }

    private int audits(String action, Accepted f) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_id = ? "
                + "AND entity_type IN ('campaign', 'escrow_payment')", Integer.class, action, f.campaign());
    }

    private int notifications(Accepted f, String type) {
        return jdbc.queryForObject("SELECT count(*) FROM notification WHERE campaign_id = ? AND type = ?", Integer.class,
                f.campaign(), type);
    }

    private String operationStatus(Release f) {
        return jdbc.queryForObject("SELECT status FROM escrow_release_operation WHERE id = ?", String.class, f.operation());
    }

    private String operationKey(Release f) {
        return jdbc.queryForObject("SELECT operation_key FROM escrow_release_operation WHERE id = ?", String.class,
                f.operation());
    }

    private long creator(Release f) {
        return f.creator();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test synchronization timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Accepted awaitingPayment() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'K', '70000000')",
                brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Lara', 'Burgers', 'Beirut', 1000, 5000)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Cutover', 'AWAITING_PAYMENT', 50000, 65000, current_date + 1, current_date + 10,
                        now() - interval '2 days', now() - interval '1 day', now() + interval '2 days')
                RETURNING id
                """, Long.class, brand, creator);
        return new Accepted(brand, creator, campaign);
    }

    private Release approvedRelease() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Brand', 'K', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date, proof_review_deadline)
                VALUES (?, ?, 'Cutover payout', 'PROOF_SUBMITTED', 20000, 20000, current_date, current_date,
                    now() + interval '5 days') RETURNING id
                """, Long.class, brand, creator);
        long escrow = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 20000, 'test-only', 'HELD', now()) RETURNING id", Long.class, campaign, creator);
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, campaign);
        jdbc.update("UPDATE campaign SET current_submission_id = ?, current_submission_round = 1 WHERE id = ?",
                submission, campaign);
        reviews.review(brand, campaign, submission, new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
        bus.drain();
        long operation = jdbc.queryForObject("SELECT id FROM escrow_release_operation WHERE escrow_id = ?", Long.class,
                escrow);
        return new Release(brand, creator, campaign, escrow, operation);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Accepted(long brand, long creator, long campaign) {
    }

    private record Release(long brand, long creator, long campaign, long escrow, long operation) {
    }
}
