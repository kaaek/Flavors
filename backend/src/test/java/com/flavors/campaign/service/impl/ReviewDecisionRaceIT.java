package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.mapper.ProofReviewMapper;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.ProofReviewRepository;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.proof.api.ProofFacade;
import com.flavors.service.AuditLogger;
import com.flavors.support.LockChoreography;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * EEC-95 P2c, the three ways a proof submission leaves PROOF_SUBMITTED, racing for the same campaign row lock (design R6,
 * R7, R8; tests T9, T10 and T11 for the decisions that exist today): the brand approves, the brand rejects, and Timer C
 * authorizes because the five days ran out.
 *
 * <p>All three decide in campaign, under its row lock, so they stay serialized after the split; what changed is the
 * consequence, which now travels as a command to payment. For every order the three can queue in, the first in line must
 * win and the others must find its decision and change nothing: exactly one command is written, of the winner's kind,
 * payment executes exactly that one, and the escrow ends where the winner says (held with a release operation, or frozen).
 *
 * <p>Timer C runs with a clock past the five days and the brand with the real one, which is the boundary: at that instant
 * both are "right" and only the lock decides.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.escrow.release-deadline-cron=-"})
class ReviewDecisionRaceIT {

    enum Who { APPROVE, REJECT, TIMER_C }

    @Autowired ProofReviewService reviews;
    @Autowired CampaignRepository campaigns;
    @Autowired ProofFacade proof;
    @Autowired ProofReviewRepository reviewRepository;
    @Autowired ProofReviewMapper mapper;
    @Autowired AuditLogger audit;
    @Autowired CampaignOutbox outbox;
    @Autowired DisputeOpener disputeOpener;
        @Autowired com.flavors.notification.api.NotificationWritePort notifications;
    @Autowired PlatformTransactionManager tm;
    @Autowired InProcessBus bus;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    /** A first competitor of each kind, followed by the other two in either order. */
    enum Order {
        APPROVE_REJECT_TIMER(Who.APPROVE, Who.REJECT, Who.TIMER_C),
        APPROVE_TIMER_REJECT(Who.APPROVE, Who.TIMER_C, Who.REJECT),
        REJECT_APPROVE_TIMER(Who.REJECT, Who.APPROVE, Who.TIMER_C),
        REJECT_TIMER_APPROVE(Who.REJECT, Who.TIMER_C, Who.APPROVE),
        TIMER_APPROVE_REJECT(Who.TIMER_C, Who.APPROVE, Who.REJECT),
        TIMER_REJECT_APPROVE(Who.TIMER_C, Who.REJECT, Who.APPROVE);

        final List<Who> queue;

        Order(Who... queue) {
            this.queue = List.of(queue);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Order.class)
    void theFirstDecisionInTheLockQueueWinsAndTheOthersChangeNothing(Order order) throws Exception {
        Fixture f = fixture();
        ProofReviewServiceImpl lateTimerC = new ProofReviewServiceImpl(campaigns, proof, reviewRepository, mapper, audit,
                                outbox, disputeOpener, notifications, Clock.fixed(Instant.now().plus(Duration.ofDays(6)), ZoneOffset.UTC));
        TransactionTemplate newTx = new TransactionTemplate(tm);
        newTx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);

        List<Future<Object>> outcomes = new ArrayList<>();
        try (LockChoreography race = new LockChoreography(jdbc, tx, "campaign", f.campaign())) {
            for (Who who : order.queue) {
                outcomes.add(race.queue(attempt(who, f, lateTimerC, newTx)));
            }
            race.open();
        }
        List<Object> results = new ArrayList<>();
        for (Future<Object> outcome : outcomes) {
            results.add(outcome.get(30, TimeUnit.SECONDS));
        }
        bus.drain();

        Who winner = order.queue.get(0);
        for (int i = 0; i < order.queue.size(); i++) {
            assertThat(results.get(i) instanceof Throwable).as("%s after %s: loser fails or reports no change",
                    order.queue.get(i), winner).isEqualTo(i != 0 && order.queue.get(i) != Who.TIMER_C);
        }
        assertThat(results.get(order.queue.indexOf(Who.TIMER_C))).isEqualTo(winner == Who.TIMER_C ? Boolean.TRUE
                : Boolean.FALSE);

        int authorizations = commands("payment.cmd.authorize-release", f);
        int freezes = commands("payment.cmd.freeze-escrow", f);
        assertThat(authorizations + freezes).as("exactly one money command").isEqualTo(1);
        assertThat(reviewsOf(f)).isEqualTo(winner == Who.TIMER_C ? 0 : 1); // Timer C writes no review
        if (winner == Who.REJECT) {
            assertThat(freezes).isEqualTo(1);
            assertThat(escrow(f)).isEqualTo("FROZEN");
            // T10 in full (EEC-54): the rejection opened the dispute, so the campaign is DISPUTED, not still waiting.
            assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign()))
                    .isEqualTo("DISPUTED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM dispute WHERE campaign_id = ? AND origin = 'REJECTION' "
                    + "AND status = 'OPEN'", Integer.class, f.campaign())).isEqualTo(1);
            assertThat(operations(f)).isZero();
            assertThat(jdbc.queryForObject("SELECT release_authorized_at IS NULL FROM campaign WHERE id = ?",
                    Boolean.class, f.campaign())).isTrue();
        } else {
            assertThat(authorizations).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM dispute WHERE campaign_id = ?", Integer.class,
                    f.campaign())).as("an authorized release opens no dispute").isZero();
            assertThat(escrow(f)).isEqualTo("HELD");
            assertThat(operations(f)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT release_source FROM campaign WHERE id = ?", String.class,
                    f.campaign())).isEqualTo(winner == Who.APPROVE ? "APPROVAL" : "TIMER_C");
        }
        assertThat(jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign()))
                .as("one decision, one version bump").isEqualTo(1L);
        assertThat(bus.deadLetters()).isEmpty();
    }

    private Callable<Object> attempt(Who who, Fixture f, ProofReviewServiceImpl lateTimerC, TransactionTemplate newTx) {
        return () -> {
            try {
                return switch (who) {
                    case APPROVE -> reviews.review(f.brand(), f.campaign(), f.submission(),
                            new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
                    case REJECT -> reviews.review(f.brand(), f.campaign(), f.submission(),
                            new ProofReviewRequest(ProofReviewDecision.REJECTED, "The burger never appears"));
                    case TIMER_C -> newTx.execute(s -> lateTimerC.authorizeOverdue(f.campaign()));
                };
            } catch (RuntimeException refused) {
                return refused; // a decision that lost the race is refused with a conflict
            }
        };
    }

    private int commands(String type, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                Integer.class, type, Long.toString(f.campaign()));
    }

    private int reviewsOf(Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM proof_review WHERE submission_id = ?", Integer.class,
                f.submission());
    }

    private int operations(Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM escrow_release_operation WHERE escrow_id = ?", Integer.class,
                f.escrow());
    }

    private String escrow(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM escrow_payment WHERE id = ?", String.class, f.escrow());
    }

    private Fixture fixture() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Brand', 'K', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Creator', 'Food', 'Beirut', 0, 0)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date, proof_review_deadline)
                VALUES (?, ?, 'Decision race', 'PROOF_SUBMITTED', 20000, 20000, current_date, current_date,
                    now() + interval '5 days') RETURNING id
                """, Long.class, brand, creator);
        long escrow = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, 20000, 'test-only', 'HELD', now()) RETURNING id", Long.class, campaign, creator);
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, campaign);
        jdbc.update("UPDATE campaign SET current_submission_id = ?, current_submission_round = 1 WHERE id = ?",
                submission, campaign);
        return new Fixture(brand, campaign, escrow, submission);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long campaign, long escrow, long submission) {
    }
}
