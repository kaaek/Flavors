package com.flavors.race;

import static com.flavors.support.CampaignReviewApiAssertions.assertEligibleAndSubmit;
import static com.flavors.support.CampaignReviewApiAssertions.assertIneligible;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.dto.CancelCampaignResponse;
import com.flavors.campaign.dto.DisputeEvidenceRequest;
import com.flavors.campaign.dto.DisputeResponse;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.entity.Campaign.MoneyOutcome;
import com.flavors.campaign.enums.DisputeStatus;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.campaign.service.AdminPaymentMonitoringService;
import com.flavors.campaign.service.AdminPaymentMonitoringService.Status;
import com.flavors.campaign.service.CampaignCancellationService;
import com.flavors.campaign.service.CampaignCancellationService.Side;
import com.flavors.campaign.service.DisputeService;
import com.flavors.campaign.service.ProofReviewService;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.PaymentCommandRejectedV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.exception.CampaignCancellationException;
import com.flavors.exception.DisputeConflictException;
import com.flavors.exception.DisputeNotFoundException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.dto.EscrowResponse;
import com.flavors.payment.dto.EscrowResponse.SettlementStatus;
import com.flavors.payment.service.CreatorPaymentReadService;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.payment.service.EscrowSettlementService;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.proof.TestProofSubmitter;
import com.flavors.support.LockChoreography;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * UC-F8.1 / EEC-54 end to end, saga S5 (a dispute opens and the payment freezes) and S8 (the admin decides, payment pays
 * the creator's share less the 15% fee and refunds the rest). Campaign's services, the outbox, the consumers, payment's
 * escrow, the payout worker and the refund worker are real; the broker is {@code InProcessBus} and the payment provider is
 * the demo one with the simulated payout provider (the same pair as {@code DemoPaymentGatewayIT}).
 *
 * <p>Money: an escrow of $200.00 (20,000 cents). At 60%: share 12,000, fee 1,800 (15% of the share), creator net 10,200,
 * refund 8,000: they add up to 20,000.
 */
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {"flavors.whish.mode=demo", "flavors.payout.mode=simulated",
        "flavors.payout.processing-cron=-", "flavors.escrow.release-deadline-cron=-"})
@AutoConfigureMockMvc
class DisputeSettlementIT {

    private static final long ESCROW_CENTS = 20_000;

    @Autowired ProofReviewService reviews;
    @Autowired AdminCampaignService adminCampaigns;
    @Autowired DisputeService disputes;
    @Autowired CampaignCancellationService cancellations;
    @Autowired EscrowPayoutService payouts;
    @Autowired EscrowSettlementService settlements;
    @Autowired CreatorPaymentReadService creatorPayments;
    @Autowired TestProofSubmitter proofs;
    @Autowired InProcessBus bus;
    @Autowired OutboxWriter outbox;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired AdminPaymentMonitoringService monitoring;
    @Autowired MockMvc mvc;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain(); // messages left behind by other tests must not leak into this one
    }

    // ---- TC-F8.1.1: the brand rejects, both add evidence, the admin picks 60% -------------------------------------------

    @Test
    void tcF811_aRejectionFreezesThePaymentAndSixtyPercentPaysTheCreatorLessTheFeeAndRefundsTheRest() throws Exception {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();

        // The brand rejected: DISPUTED, the dispute is OPEN with three days of evidence, the payment is frozen.
        assertThat(campaignStatus(f)).isEqualTo("DISPUTED");
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");
        assertThat(jdbc.queryForObject("SELECT status FROM dispute WHERE id = ?", String.class, dispute)).isEqualTo("OPEN");
        var openPayment = monitoring.get(f.campaign(), 0, 20).payment();
        assertThat(openPayment.disputeStatus()).isEqualTo(DisputeStatus.OPEN);
        assertThat(openPayment.paymentStatus()).isEqualTo(Status.FROZEN); // TC-F23.1.3, through the real freeze
        assertThat(creatorPayments.get(f.creator(), f.campaign()).disputeDecided()).isFalse();
        assertIneligible(mvc, f.brand(), f.campaign());

        // FR-F8.3: both sides add evidence (text and links).
        disputes.addEvidence(DisputeService.Side.BRAND, f.brand(), f.campaign(),
                new DisputeEvidenceRequest("The post was never published.", "https://example.com/proof-missing"));
        disputes.addEvidence(DisputeService.Side.CREATOR, f.creator(), f.campaign(),
                new DisputeEvidenceRequest(null, "https://example.com/the-post"));

        // FR-F8.4: the admin sees the dispute in the list, with both sides' evidence.
        assertThat(disputes.listOpen()).extracting(s -> s.disputeId()).contains(dispute);
        var detail = disputes.detail(dispute);
        assertThat(detail.dispute().evidence()).extracting(e -> e.side()).containsExactly("BRAND", "CREATOR");
        assertThat(detail.dispute().reason()).isEqualTo("Missing delivery");
        assertThat(detail.escrowStatus()).isEqualTo("FROZEN");
        assertThat(detail.latestSubmissionId()).isEqualTo(f.submission());

        // FR-F8.5: the admin chooses 60%. Campaign decides under its lock; nothing has moved yet.
        DisputeResponse decided = disputes.decide(f.admin(), dispute, 60);
        assertThat(decided.status()).isEqualTo("DECIDED");
        assertThat(decided.settlement()).isEqualTo(new DisputeResponse.Settlement(12_000, 1_800, 10_200, 8_000));
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");
        assertThat(campaignStatus(f)).isEqualTo("DISPUTED");
        var decidedPayment = monitoring.get(f.campaign(), 0, 20).payment();
        assertThat(decidedPayment.disputeStatus()).isEqualTo(DisputeStatus.DECIDED);
        assertThat(decidedPayment.paymentStatus()).isEqualTo(Status.SETTLEMENT_PENDING);
        assertThat(decidedPayment.moneyOutcome()).isNull();
        assertThat(decidedPayment.escrow().settlement()).isNull();
        var beforeCommand = creatorPayments.get(f.creator(), f.campaign());
        assertThat(beforeCommand.disputeDecided()).isTrue();
        assertThat(beforeCommand.escrow().settlementStatus()).isNull();
        assertIneligible(mvc, f.brand(), f.campaign());

        // Payment executes: one release operation of the share, one refund of the rest. Still frozen: no money yet.
        bus.drain();
        assertThat(jdbc.queryForMap("SELECT original_amount_cents, fee_cents, creator_net_cents, authorization_source, "
                + "submission_id, review_id, dispute_id FROM escrow_release_operation WHERE escrow_id = ?", f.escrow()))
                .containsEntry("original_amount_cents", 12_000L).containsEntry("fee_cents", 1_800L)
                .containsEntry("creator_net_cents", 10_200L).containsEntry("authorization_source", "DISPUTE_DECISION")
                .containsEntry("submission_id", null).containsEntry("review_id", null)
                .containsEntry("dispute_id", dispute);
        assertThat(jdbc.queryForMap("SELECT amount_cents, reason, status, dispute_id FROM escrow_refund_operation "
                + "WHERE escrow_id = ?", f.escrow())).containsEntry("amount_cents", 8_000L)
                .containsEntry("reason", "DISPUTE_REMAINDER").containsEntry("status", "AUTHORIZED");
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");
        var authorizedPayment = monitoring.get(f.campaign(), 0, 20).payment();
        assertThat(authorizedPayment.escrow().payoutStatus()).isEqualTo(PayoutStatus.AUTHORIZED);
        assertThat(authorizedPayment.escrow().refunds().authorizedCents()).isEqualTo(8_000);
        assertThat(authorizedPayment.escrow().settlement().settledAt()).isNull();

        // The creator's share goes out (the pre-dispatch check asks campaign, which says DISPUTE_DECISION, 60%).
        assertThat(payout(f)).isTrue();
        assertThat(escrowStatus(f)).as("the refund half is still outstanding").isEqualTo("FROZEN");
        var payoutFirst = creatorPayments.get(f.creator(), f.campaign()).escrow();
        assertThat(payoutFirst.payoutStatus()).isEqualTo(PayoutStatus.CONFIRMED);
        assertThat(payoutFirst.refundedCents()).isZero();
        assertThat(payoutFirst.moneyOutcome()).isNull();
        bus.drain();
        assertThat(campaignStatus(f)).as("campaign completes only when the whole decision is executed")
                .isEqualTo("DISPUTED");
        var partialPayment = monitoring.get(f.campaign(), 0, 20).payment();
        assertThat(partialPayment.settlementPending()).isTrue();
        assertThat(partialPayment.escrow().paidOutCents()).isEqualTo(10_200);
        assertThat(partialPayment.escrow().refundedCents()).isZero();
        assertIneligible(mvc, f.brand(), f.campaign());

        // The remainder goes back to the brand; the last half to confirm settles the escrow, once.
        assertThat(refund(f)).isTrue();
        assertThat(jdbc.queryForMap("SELECT status, fee_cents, creator_net_cents, refunded_cents FROM escrow_payment "
                + "WHERE id = ?", f.escrow())).containsEntry("status", "RELEASED").containsEntry("fee_cents", 1_800L)
                .containsEntry("creator_net_cents", 10_200L).containsEntry("refunded_cents", 8_000L);
        bus.drain();

        // FR-F8.6: recorded in the campaign's history, and final.
        assertThat(campaignStatus(f)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT money_outcome FROM campaign WHERE id = ?", String.class, f.campaign()))
                .isEqualTo("SPLIT");
        assertEligibleAndSubmit(mvc, f.brand(), f.campaign());
        var splitPayment = monitoring.get(f.campaign(), 0, 20).payment();
        assertThat(splitPayment.paymentStatus()).isEqualTo(Status.SPLIT);
        assertThat(splitPayment.moneyOutcome()).isEqualTo(MoneyOutcome.SPLIT);
        assertThat(splitPayment.settlementPending()).isFalse();
        assertThat(splitPayment.escrow().amountCents()).isEqualTo(ESCROW_CENTS);
        assertThat(splitPayment.escrow().paidOutCents()).isEqualTo(10_200);
        assertThat(splitPayment.escrow().refundedCents()).isEqualTo(8_000);
        assertThat(splitPayment.escrow().refunds().confirmedCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT settled_at IS NOT NULL FROM dispute WHERE id = ?", Boolean.class, dispute))
                .isTrue();
        assertThat(audits("DISPUTE_OPENED", dispute)).isEqualTo(1);
        assertThat(audits("DISPUTE_DECIDED", dispute)).isEqualTo(1);
        assertThat(audits("DISPUTE_SETTLED", dispute)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT sum(amount_cents) FROM payment_transaction WHERE escrow_id = ? "
                + "AND type IN ('RELEASE', 'REFUND')", Long.class, f.escrow()))
                .as("what left the escrow: the creator's net and the refund (the fee stays with Flavors)")
                .isEqualTo(10_200L + 8_000L);
        assertThat(disputes.listOpen()).extracting(s -> s.disputeId()).doesNotContain(dispute);
        assertThat(bus.deadLetters()).isEmpty();
        assertThat(bus.parked()).isEmpty();
    }

    // ---- TC-F8.1.2: a cancellation after work started enters the same process (EX-F8.1.1) -------------------------------

    @Test
    void tcF812_aCancellationAfterWorkStartedOpensTheSameDisputeAndTheSamePaymentFreeze() {
        Fixture f = startedCampaignWithoutProof();

        CancelCampaignResponse response = cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(),
                UUID.randomUUID().toString());

        assertThat(response.stage()).isEqualTo("WORK_STARTED");
        assertThat(response.outcome()).isEqualTo("DISPUTE_OPENED");
        assertThat(response.status()).isEqualTo("DISPUTED");
        assertThat(response.refundPending()).isFalse();
        long dispute = disputeOf(f);
        assertThat(jdbc.queryForMap("SELECT origin, status, review_id, opened_by FROM dispute WHERE id = ?", dispute))
                .containsEntry("origin", "CANCELLATION").containsEntry("status", "OPEN")
                .containsEntry("review_id", null).containsEntry("opened_by", f.creator());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.cmd.refund-escrow' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign())))
                .as("a dispute decides the money, not the cancellation").isZero();
        bus.drain();
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");

        // The same process: a dispute with no proof at all is decided like any other (a 100% share, here).
        disputes.decide(f.admin(), dispute, 100);
        bus.drain();
        assertThat(jdbc.queryForMap("SELECT original_amount_cents, submission_id, dispute_id FROM "
                + "escrow_release_operation WHERE escrow_id = ?", f.escrow()))
                .containsEntry("original_amount_cents", 20_000L).containsEntry("submission_id", null)
                .containsEntry("dispute_id", dispute);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_refund_operation WHERE escrow_id = ?", Integer.class,
                f.escrow())).isZero();
        assertThat(payout(f)).isTrue();
        bus.drain();
        assertThat(escrowStatus(f)).isEqualTo("RELEASED");
        assertThat(campaignStatus(f)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT money_outcome FROM campaign WHERE id = ?", String.class, f.campaign()))
                .isEqualTo("RELEASED");
    }

    @Test
    void aCancelAfterTheDisputeOpenedIsRefusedAndOpensNothingMore() {
        Fixture f = rejectedCampaign();
        assertThatThrownBy(() -> cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), UUID.randomUUID().toString()))
                .isInstanceOf(CampaignCancellationException.class).hasMessageContaining("already in the dispute process");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dispute WHERE campaign_id = ?", Integer.class, f.campaign()))
                .isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"OPEN", "DECIDED"})
    void adminRemovalRefusesADisputeAwaitingSettlement(String disputeStatus) {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        if (disputeStatus.equals("DECIDED")) {
            disputes.decide(f.admin(), dispute, 60);
            bus.drain();
        }

        Map<String, Object> before = disputeRow(dispute);
        assertThat(before).containsEntry("status", disputeStatus).containsEntry("settled_at", null);
        List<Map<String, Object>> settlement = settlementRows(f);
        assertThat(settlement).hasSize(disputeStatus.equals("DECIDED") ? 1 : 0)
                .allSatisfy(row -> assertThat(row).containsEntry("settled_at", null));
        List<Map<String, Object>> releases = jdbc.queryForList(
                "SELECT * FROM escrow_release_operation WHERE escrow_id = ?", f.escrow());
        List<Map<String, Object>> refunds = refundRows(f);
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");
        assertThat(commands(RefundEscrowV1.TYPE, f)).isZero();

        assertThatThrownBy(() -> adminCampaigns.remove(f.campaign(), f.admin(), "Rules violation"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        bus.drain();

        assertThat(campaignStatus(f)).isEqualTo("DISPUTED");
        assertThat(commands(RefundEscrowV1.TYPE, f)).isZero();
        assertThat(disputeRow(dispute)).isEqualTo(before);
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");
        assertThat(settlementRows(f)).isEqualTo(settlement);
        assertThat(jdbc.queryForList("SELECT * FROM escrow_release_operation WHERE escrow_id = ?", f.escrow()))
                .isEqualTo(releases);
        assertThat(refundRows(f)).isEqualTo(refunds);
        assertThat(bus.deadLetters()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGeneralRefundCannotTakeTheFrozenBalance(boolean settlementAuthorized) {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        if (settlementAuthorized) {
            // A zero-percent decision reserves the whole balance without creating a release operation.
            disputes.decide(f.admin(), dispute, 0);
            bus.drain();
        }
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");
        List<Map<String, Object>> settlement = settlementRows(f);
        List<Map<String, Object>> refunds = refundRows(f);
        assertThat(settlement).hasSize(settlementAuthorized ? 1 : 0);
        assertThat(refunds).hasSize(settlementAuthorized ? 1 : 0)
                .allSatisfy(row -> assertThat(row).containsEntry("status", "AUTHORIZED"));
        long version = jdbc.queryForObject("SELECT last_campaign_version FROM escrow_payment WHERE id = ?",
                Long.class, f.escrow());

        tx.executeWithoutResult(s -> outbox.write(RefundEscrowV1.TYPE, RefundEscrowV1.VERSION,
                "campaign", Long.toString(f.campaign()), version + 1,
                new RefundEscrowV1(f.campaign(), "REMOVED_BY_ADMIN", ESCROW_CENTS, null, version + 1)));
        bus.drain();

        assertThat(jdbc.queryForList("SELECT payload->>'reason' FROM outbox WHERE type = ? AND aggregate_id = ?",
                String.class, PaymentCommandRejectedV1.TYPE, Long.toString(f.campaign())))
                .containsExactly("ESCROW_RESERVED_FOR_DISPUTE");
        assertThat(jdbc.queryForMap("SELECT status, refunded_cents, last_campaign_version FROM escrow_payment "
                + "WHERE id = ?", f.escrow())).containsEntry("status", "FROZEN").containsEntry("refunded_cents", 0L)
                .containsEntry("last_campaign_version", version);
        assertThat(commands(PaymentEscrowRefundedV1.TYPE, f)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_transaction WHERE escrow_id = ? AND type = 'REFUND'",
                Integer.class, f.escrow())).isZero();
        assertThat(settlementRows(f)).isEqualTo(settlement);
        assertThat(refundRows(f)).isEqualTo(refunds);

        if (!settlementAuthorized) {
            disputes.decide(f.admin(), dispute, 0);
            bus.drain();
        }
        assertThat(refund(f)).isTrue();
        bus.drain();
        assertThat(escrowStatus(f)).isEqualTo("REFUNDED");
        assertThat(campaignStatus(f)).isEqualTo("COMPLETED");
        assertThat(bus.deadLetters()).isEmpty();
        assertThat(bus.parked()).isEmpty();
    }

    // ---- TC-F8.1.3: 0% is a full refund ---------------------------------------------------------------------------------

    @Test
    void tcF813_zeroPercentRefundsTheBrandInFullAndTheEscrowIsRefunded() throws Exception {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();

        disputes.decide(f.admin(), dispute, 0);
        bus.drain();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_release_operation WHERE escrow_id = ?", Integer.class,
                f.escrow())).as("nothing is released to the creator").isZero();
        assertThat(refund(f)).isTrue();
        bus.drain();

        assertThat(jdbc.queryForMap("SELECT status, fee_cents, creator_net_cents, refunded_cents FROM escrow_payment "
                + "WHERE id = ?", f.escrow())).containsEntry("status", "REFUNDED").containsEntry("fee_cents", 0L)
                .containsEntry("creator_net_cents", 0L).containsEntry("refunded_cents", ESCROW_CENTS);
        assertThat(campaignStatus(f)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT money_outcome FROM campaign WHERE id = ?", String.class, f.campaign()))
                .isEqualTo("REFUNDED");
        assertEligibleAndSubmit(mvc, f.brand(), f.campaign());
        assertThat(monitoring.get(f.campaign(), 0, 20).payment().paymentStatus()).isEqualTo(Status.REFUNDED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_transaction WHERE escrow_id = ? AND type = 'REFUND' "
                + "AND status = 'SUCCEEDED' AND amount_cents = 20000", Integer.class, f.escrow())).isEqualTo(1);
        var view = creatorPayments.get(f.creator(), f.campaign()).escrow();
        assertThat(view.refundedCents()).isEqualTo(ESCROW_CENTS);
        assertThat(view.moneyOutcome()).isEqualTo(EscrowResponse.MoneyOutcome.REFUNDED);
        assertThat(view.refundStatus()).isEqualTo("CONFIRMED");
        assertThat(view.settlementStatus()).isEqualTo(SettlementStatus.SETTLED);
        assertThat(view.creatorNetCents()).isNull();
    }

    @Test
    void oneHundredPercentPaysTheCreatorTheWholeEscrowLessTheFeeAndRefundsNothing() throws Exception {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        disputes.decide(f.admin(), dispute, 100);
        bus.drain();
        payout(f);
        bus.drain();

        assertThat(jdbc.queryForMap("SELECT status, fee_cents, creator_net_cents, refunded_cents FROM escrow_payment "
                + "WHERE id = ?", f.escrow())).containsEntry("status", "RELEASED").containsEntry("fee_cents", 3_000L)
                .containsEntry("creator_net_cents", 17_000L).containsEntry("refunded_cents", 0L);
        assertThat(jdbc.queryForObject("SELECT money_outcome FROM campaign WHERE id = ?", String.class, f.campaign()))
                .isEqualTo("RELEASED");
        assertEligibleAndSubmit(mvc, f.brand(), f.campaign());
    }

    @Test
    void theFeeIsRoundedHalfUpOnTheShareOnly() {
        // 333 cents at 50%: share 166.5 -> 167, fee 15% of 167 = 25.05 -> 25, net 142, refund 166. Nothing is lost.
        Fixture f = rejectedCampaign(333);
        long dispute = disputeOf(f);
        bus.drain();
        disputes.decide(f.admin(), dispute, 50);
        bus.drain();
        var pending = creatorPayments.get(f.creator(), f.campaign()).escrow();
        assertThat(pending.settlementStatus()).isEqualTo(SettlementStatus.PENDING);
        assertThat(pending.payoutStatus()).isEqualTo(PayoutStatus.AUTHORIZED);
        assertThat(pending.refundStatus()).isEqualTo("AUTHORIZED");
        assertThat(pending.refundAmountCents()).isEqualTo(166);
        assertThat(pending.refundedCents()).isZero();
        assertThat(pending.moneyOutcome()).isNull();
        refund(f);
        var refundFirst = creatorPayments.get(f.creator(), f.campaign()).escrow();
        assertThat(refundFirst.refundStatus()).isEqualTo("CONFIRMED");
        assertThat(refundFirst.refundedCents()).isEqualTo(166);
        assertThat(refundFirst.moneyOutcome()).isNull();
        assertThat(refundFirst.settlementStatus()).isEqualTo(SettlementStatus.PENDING);
        payout(f);
        bus.drain();

        assertThat(jdbc.queryForMap("SELECT status, fee_cents, creator_net_cents, refunded_cents FROM escrow_payment "
                + "WHERE id = ?", f.escrow())).containsEntry("status", "RELEASED").containsEntry("fee_cents", 25L)
                .containsEntry("creator_net_cents", 142L).containsEntry("refunded_cents", 166L);
        assertThat(campaignStatus(f)).isEqualTo("COMPLETED");
        var settled = creatorPayments.list(f.creator(), 0, 20).content().getFirst().escrow();
        assertThat(settled.moneyOutcome()).isEqualTo(EscrowResponse.MoneyOutcome.SPLIT);
        assertThat(settled.settlementStatus()).isEqualTo(SettlementStatus.SETTLED);
        assertThat(settled.creatorGrossCents()).isEqualTo(167);
        assertThat(settled.feeCents()).isEqualTo(25);
        assertThat(settled.creatorNetCents()).isEqualTo(142);
        assertThat(settled.refundedCents()).isEqualTo(166);
        assertThat(settled.feeCents() + settled.creatorNetCents() + settled.refundedCents())
                .isEqualTo(settled.amountCents());
    }

    // ---- TC-F8.1.4: a decision is final (and a retry is not a change) --------------------------------------------------

    @Test
    void tcF814_aDecidedDisputeCannotBeChangedByAnyoneAndTheSameDecisionAgainChangesNothing() {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        DisputeResponse first = disputes.decide(f.admin(), dispute, 60);

        assertThatThrownBy(() -> disputes.decide(f.admin(), dispute, 30)).isInstanceOf(DisputeConflictException.class)
                .hasMessageContaining("final");
        assertThatThrownBy(() -> disputes.decide(f.otherAdmin(), dispute, 100)).isInstanceOf(DisputeConflictException.class);
        assertThatThrownBy(() -> disputes.decide(f.otherAdmin(), dispute, 0)).isInstanceOf(DisputeConflictException.class);
        // The identical request again (a retried HTTP call, or the other admin agreeing) returns the decision as it is.
        assertThat(disputes.decide(f.otherAdmin(), dispute, 60)).isEqualTo(first);

        assertThat(jdbc.queryForMap("SELECT creator_share_percent, decided_by FROM dispute WHERE id = ?", dispute))
                .containsEntry("creator_share_percent", 60).containsEntry("decided_by", f.admin());
        assertThat(commands("payment.cmd.settle-dispute", f)).as("one decision, one command").isEqualTo(1);
        assertThat(audits("DISPUTE_DECIDED", dispute)).isEqualTo(1);
        bus.drain();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_dispute_settlement WHERE escrow_id = ?", Integer.class,
                f.escrow())).isEqualTo(1);
    }

    @Test
    void theSharePercentIsRangeChecked() {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        assertThatThrownBy(() -> disputes.decide(f.admin(), dispute, -1)).isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> disputes.decide(f.admin(), dispute, 101)).isInstanceOf(ValidationFailedException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM dispute WHERE id = ?", String.class, dispute)).isEqualTo("OPEN");
        assertThat(commands("payment.cmd.settle-dispute", f)).isZero();
    }

    // ---- EX-F8.1.2 and the deadlines (FR-F8.3, FR-F8.5) ----------------------------------------------------------------

    @Test
    void aSideThatAddsNoEvidenceDoesNotStopTheAdminFromDecidingWithWhatExists() {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        disputes.addEvidence(DisputeService.Side.BRAND, f.brand(), f.campaign(),
                new DisputeEvidenceRequest("Only the brand wrote.", null));

        assertThat(disputes.decide(f.admin(), dispute, 25).status()).isEqualTo("DECIDED");
        assertThat(disputes.view(DisputeService.Side.CREATOR, f.creator(), f.campaign()).evidence()).hasSize(1);
    }

    @Test
    void evidenceIsRefusedAfterThreeDaysAndAfterTheDecision() {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        assertThat(disputes.view(DisputeService.Side.BRAND, f.brand(), f.campaign()).canAddEvidence()).isTrue();

        jdbc.update("UPDATE dispute SET evidence_deadline = now() - interval '1 second' WHERE id = ?", dispute);

        assertThat(disputes.view(DisputeService.Side.BRAND, f.brand(), f.campaign()).canAddEvidence()).isFalse();
        assertThatThrownBy(() -> disputes.addEvidence(DisputeService.Side.CREATOR, f.creator(), f.campaign(),
                new DisputeEvidenceRequest("Too late.", null))).isInstanceOf(DisputeConflictException.class)
                .hasMessageContaining("three days");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dispute_evidence WHERE dispute_id = ?", Integer.class,
                dispute)).isZero();

        // EX-F8.1.2 again: the admin still decides after the evidence window, and after the decision nothing can be added.
        disputes.decide(f.admin(), dispute, 50);
        jdbc.update("UPDATE dispute SET evidence_deadline = now() + interval '1 day' WHERE id = ?", dispute);
        assertThatThrownBy(() -> disputes.addEvidence(DisputeService.Side.BRAND, f.brand(), f.campaign(),
                new DisputeEvidenceRequest("After the decision.", null))).isInstanceOf(DisputeConflictException.class)
                .hasMessageContaining("decided");
    }

    @Test
    void theAdminsSevenDaysAreATargetNotATimerAnOverdueDisputeStaysOpenAndCanStillBeDecided() {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        jdbc.update("UPDATE dispute SET opened_at = now() - interval '8 days', "
                + "evidence_deadline = now() - interval '5 days' WHERE id = ?", dispute);

        var overdue = disputes.listOpen().stream().filter(s -> s.disputeId() == dispute).findFirst().orElseThrow();
        assertThat(overdue.overdue()).isTrue();
        assertThat(disputes.detail(dispute).overdue()).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM dispute WHERE id = ?", String.class, dispute)).isEqualTo("OPEN");
        assertThat(campaignStatus(f)).isEqualTo("DISPUTED");
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");

        assertThat(disputes.decide(f.admin(), dispute, 40).status()).isEqualTo("DECIDED");
    }

    @Test
    void evidenceIsValidatedAndOnlyThePartiesCanAddOrReadIt() {
        Fixture f = rejectedCampaign();
        long stranger = user("BRAND");
        long otherCreator = user("CREATOR");

        assertThatThrownBy(() -> disputes.addEvidence(DisputeService.Side.BRAND, f.brand(), f.campaign(),
                new DisputeEvidenceRequest("  ", null))).isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> disputes.addEvidence(DisputeService.Side.BRAND, f.brand(), f.campaign(),
                new DisputeEvidenceRequest(null, "javascript:alert(1)"))).isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> disputes.addEvidence(DisputeService.Side.BRAND, f.brand(), f.campaign(),
                new DisputeEvidenceRequest("x".repeat(2001), null))).isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> disputes.addEvidence(DisputeService.Side.BRAND, stranger, f.campaign(),
                new DisputeEvidenceRequest("Not mine.", null))).isInstanceOf(DisputeNotFoundException.class);
        assertThatThrownBy(() -> disputes.addEvidence(DisputeService.Side.CREATOR, otherCreator, f.campaign(),
                new DisputeEvidenceRequest("Not mine.", null))).isInstanceOf(DisputeNotFoundException.class);
        // A creator cannot pass as the brand and the brand cannot pass as the creator.
        assertThatThrownBy(() -> disputes.addEvidence(DisputeService.Side.BRAND, f.creator(), f.campaign(),
                new DisputeEvidenceRequest("Wrong side.", null))).isInstanceOf(DisputeNotFoundException.class);
        assertThatThrownBy(() -> disputes.view(DisputeService.Side.BRAND, stranger, f.campaign()))
                .isInstanceOf(DisputeNotFoundException.class);
        assertThat(disputes.view(DisputeService.Side.CREATOR, f.creator(), f.campaign()).evidence()).isEmpty();
    }

    // ---- the races (design R16, R17, R21; T14, T19, T20) ----------------------------------------------------------------

    @Test
    void t19_twoAdminsDecidingTogetherLeaveOneDecisionAndOneCommand() throws Exception {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        List<Future<Object>> results;
        try (LockChoreography race = new LockChoreography(jdbc, tx, "campaign", f.campaign())) {
            results = List.of(
                    race.queue(() -> attempt(() -> disputes.decide(f.admin(), dispute, 60))),
                    race.queue(() -> attempt(() -> disputes.decide(f.otherAdmin(), dispute, 20))));
            race.open();
        }
        long accepted = results.stream().map(DisputeSettlementIT::get).filter(r -> r instanceof DisputeResponse).count();
        long refused = results.stream().map(DisputeSettlementIT::get).filter(r -> r instanceof DisputeConflictException)
                .count();

        assertThat(accepted).isEqualTo(1);
        assertThat(refused).isEqualTo(1);
        assertThat(commands("payment.cmd.settle-dispute", f)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT creator_share_percent FROM dispute WHERE id = ?", Integer.class, dispute))
                .isEqualTo(60); // the first in the lock queue won, and the second saw its decision
        bus.drain();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_dispute_settlement WHERE escrow_id = ?", Integer.class,
                f.escrow())).isEqualTo(1);
    }

    @Test
    void t20_thePayoutAndTheRefundConfirmingAtTheSameMomentSettleTheEscrowExactlyOnce() throws Exception {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        disputes.decide(f.admin(), dispute, 60);
        bus.drain();
        long operation = jdbc.queryForObject("SELECT id FROM escrow_release_operation WHERE escrow_id = ?", Long.class,
                f.escrow());
        long refund = jdbc.queryForObject("SELECT id FROM escrow_refund_operation WHERE escrow_id = ?", Long.class,
                f.escrow());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Future<Boolean> payout = pool.submit(() -> {
                start.await();
                return payouts.processOperation(operation);
            });
            Future<Boolean> back = pool.submit(() -> {
                start.await();
                return settlements.processRefund(refund);
            });
            start.countDown();
            assertThat(payout.get(30, TimeUnit.SECONDS)).isTrue();
            assertThat(back.get(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        bus.drain();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'DISPUTE_SETTLED' "
                + "AND entity_type = 'escrow_payment' AND entity_id = ?", Integer.class, f.escrow())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.dispute-settled' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()))).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT status, fee_cents + creator_net_cents + refunded_cents AS total "
                + "FROM escrow_payment WHERE id = ?", f.escrow())).containsEntry("status", "RELEASED")
                .containsEntry("total", ESCROW_CENTS);
        assertThat(campaignStatus(f)).isEqualTo("COMPLETED");
        // And running both again changes nothing.
        assertThat(payouts.processOperation(operation)).isFalse();
        assertThat(settlements.processRefund(refund)).isFalse();
    }

    @Test
    void t14_aSettleThatArrivesBeforeTheFreezeAppliesFromHeldAndTheLateFreezeIsDropped() {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        // The freeze command is "delayed": it stays in the outbox while the decision overtakes it.
        jdbc.update("UPDATE outbox SET published_at = now() WHERE type = 'payment.cmd.freeze-escrow' "
                + "AND payload->>'campaignId' = ?", Long.toString(f.campaign()));
        disputes.decide(f.admin(), dispute, 70);
        bus.drain();

        assertThat(escrowStatus(f)).as("settle froze it itself").isEqualTo("FROZEN");
        assertThat(jdbc.queryForMap("SELECT original_amount_cents FROM escrow_release_operation WHERE escrow_id = ?",
                f.escrow())).containsEntry("original_amount_cents", 14_000L);

        // Now the old freeze arrives (version 1 is not newer than the settle's version 2): dropped, nothing changes.
        jdbc.update("UPDATE outbox SET published_at = NULL WHERE type = 'payment.cmd.freeze-escrow' "
                + "AND payload->>'campaignId' = ?", Long.toString(f.campaign()));
        bus.drain();
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'PAYMENT_COMMAND_STALE' "
                + "AND entity_id = ?", Integer.class, f.escrow())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_dispute_settlement WHERE escrow_id = ?", Integer.class,
                f.escrow())).isEqualTo(1);
        assertThat(bus.deadLetters()).isEmpty();
    }

    @Test
    void aSettleThatArrivesBeforeTheHoldIsRetriedNotRejected() {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        jdbc.update("UPDATE escrow_payment SET status = 'PENDING', held_at = NULL WHERE id = ?", f.escrow());
        disputes.decide(f.admin(), dispute, 60);
        bus.deliverOutbox();
        assertThat(bus.parked()).hasSize(1);
        jdbc.update("UPDATE escrow_payment SET status = 'FROZEN', held_at = now() WHERE id = ?", f.escrow());
        bus.drain();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_dispute_settlement WHERE escrow_id = ?", Integer.class,
                f.escrow())).isEqualTo(1);
    }

    @Test
    void anotherDecisionForTheSameEscrowIsRejectedByPaymentAndChangesNothing() {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        disputes.decide(f.admin(), dispute, 60);
        bus.drain();
        // A forged command for another percent at a newer version (campaign never sends it: it refuses a second decision).
        int version = jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Integer.class, f.campaign());
        String forged = """
                {"campaignId": %d, "disputeId": %d, "creatorSharePercent": 10, "decidedBy": %d,
                 "decidedAt": "2026-11-29T10:00:00Z", "campaignVersion": %d}
                """.formatted(f.campaign(), dispute, f.admin(), version + 5);
        jdbc.update("INSERT INTO outbox (message_id, type, version, aggregate_type, aggregate_id, state_version, "
                + "occurred_at, payload) VALUES (?, 'payment.cmd.settle-dispute', 1, 'campaign', ?, ?, now(), ?::jsonb)", UUID.randomUUID(),
                Long.toString(f.campaign()), (long) version + 5, forged);
        bus.drain();

        assertThat(jdbc.queryForObject("SELECT creator_share_percent FROM escrow_dispute_settlement WHERE escrow_id = ?",
                Integer.class, f.escrow())).isEqualTo(60);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'payment.command-rejected' "
                + "AND payload->>'campaignId' = ? AND payload->>'reason' = 'DIFFERENT_SETTLEMENT_EXISTS'",
                Integer.class, Long.toString(f.campaign()))).isEqualTo(1);
    }

    @Test
    void t11_afterTheReleaseIsAuthorizedNeitherARejectionNorACancelOpensADispute() {
        Fixture f = fixture("ACTIVE", ESCROW_CENTS, true);
        reviews.review(f.brand(), f.campaign(), f.submission(), new ProofReviewRequest(ProofReviewDecision.APPROVED, null));
        bus.drain();
        long version = jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign());
        int commandsBefore = jdbc.queryForObject("SELECT count(*) FROM outbox WHERE payload->>'campaignId' = ?",
                Integer.class, Long.toString(f.campaign()));

        // Approval is irrevocable (design Q5): the brand cannot reject afterwards, and neither side can cancel into a dispute.
        assertThatThrownBy(() -> reviews.review(f.brand(), f.campaign(), f.submission(),
                new ProofReviewRequest(ProofReviewDecision.REJECTED, "Changed my mind")))
                .isInstanceOf(com.flavors.exception.DeliveryProofConflictException.class);
        for (Side side : Side.values()) {
            assertThatThrownBy(() -> cancellations.cancel(side, side == Side.BRAND ? f.brand() : f.creator(),
                    f.campaign(), UUID.randomUUID().toString())).isInstanceOf(CampaignCancellationException.class);
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM dispute WHERE campaign_id = ?", Integer.class, f.campaign()))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign()))
                .isEqualTo(version);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE payload->>'campaignId' = ?", Integer.class,
                Long.toString(f.campaign()))).as("no command, no event").isEqualTo(commandsBefore);
        assertThat(campaignStatus(f)).isEqualTo("PROOF_SUBMITTED");
    }

    // ---- a provider that cannot refund leaves the refund visibly outstanding --------------------------------------------

    @Test
    void aRefundThatTheProviderCannotDoStaysAuthorizedAndTheDisputeIsNotSettledUntilItIs() {
        Fixture f = rejectedCampaign();
        long dispute = disputeOf(f);
        bus.drain();
        jdbc.update("UPDATE escrow_payment SET provider = 'WHISH' WHERE id = ?", f.escrow()); // collection-only (design Q2)
        disputes.decide(f.admin(), dispute, 60);
        bus.drain();
        payout(f);
        bus.drain();

        assertThat(refund(f)).isFalse();
        assertThat(jdbc.queryForMap("SELECT status, last_error_code, attempts FROM escrow_refund_operation WHERE "
                + "escrow_id = ?", f.escrow())).containsEntry("status", "AUTHORIZED")
                .containsEntry("last_error_code", "REFUND_PROVIDER_UNSUPPORTED").containsEntry("attempts", 1);
        // EEC-108: retrying cannot help, so the stuck-refund alert is raised on the first attempt.
        assertThat(jdbc.queryForObject("SELECT stuck_alerted_at IS NOT NULL FROM escrow_refund_operation "
                + "WHERE escrow_id = ?", Boolean.class, f.escrow())).isTrue();
        var refunds = monitoring.get(f.campaign(), 0, 20).payment().escrow().refunds();
        assertThat(refunds.needsAttention()).isTrue();
        assertThat(refunds.attempts()).isEqualTo(1);
        assertThat(refunds.lastErrorCode()).isEqualTo("REFUND_PROVIDER_UNSUPPORTED");
        assertThat(refunds.authorizedAt()).isNotNull();
        assertThat(escrowStatus(f)).isEqualTo("FROZEN");
        assertThat(campaignStatus(f)).isEqualTo("DISPUTED");
        assertThat(jdbc.queryForObject("SELECT settled_at IS NULL FROM dispute WHERE id = ?", Boolean.class, dispute))
                .isTrue();
    }

    // ---- fixtures -------------------------------------------------------------------------------------------------------

    private Fixture rejectedCampaign() {
        return rejectedCampaign(ESCROW_CENTS);
    }

    private Fixture rejectedCampaign(long amount) {
        Fixture f = fixture("ACTIVE", amount, true);
        reviews.review(f.brand(), f.campaign(), f.submission(),
                new ProofReviewRequest(ProofReviewDecision.REJECTED, "Missing delivery"));
        return f;
    }

    private Fixture startedCampaignWithoutProof() {
        return fixture("ACTIVE", ESCROW_CENTS, false);
    }

    private Fixture fixture(String status, long amount, boolean withProof) {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'K', '1')",
                brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Lara', 'Burgers', 'Beirut', 0, 0)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Dispute', ?, ?, ?, current_date - 3, current_date + 7, now() - interval '6 days',
                    now() - interval '5 days', now() - interval '2 days') RETURNING id
                """, Long.class, brand, creator, status, amount, amount);
        long escrow = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at) "
                + "VALUES (?, ?, ?, 'DEMO', 'HELD', now()) RETURNING id", Long.class, campaign, creator, amount);
        long charge = jdbc.queryForObject("INSERT INTO payment_transaction (escrow_id, type, status, amount_cents, "
                + "provider_ref, activation_outcome) VALUES (?, 'CHARGE', 'SUCCEEDED', ?, ?, 'ACTIVATED') RETURNING id",
                Long.class, escrow, amount, "demo:" + UUID.randomUUID());
        jdbc.update("UPDATE campaign SET activated_charge_txn_id = ? WHERE id = ?", charge, campaign);
        long submission = withProof ? proofs.submit(campaign, "https://example.com/post") : 0;
        return new Fixture(brand, creator, campaign, escrow, submission, user("ADMIN"), user("ADMIN"));
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    /** Runs the payout of this escrow's dispute share (the other tests' leftovers in the shared database stay untouched). */
    private boolean payout(Fixture f) {
        return payouts.processOperation(jdbc.queryForObject("SELECT id FROM escrow_release_operation WHERE escrow_id = ?",
                Long.class, f.escrow()));
    }

    /** Runs the refund of this escrow's dispute remainder. */
    private boolean refund(Fixture f) {
        return settlements.processRefund(jdbc.queryForObject("SELECT id FROM escrow_refund_operation WHERE escrow_id = ?",
                Long.class, f.escrow()));
    }

    private long disputeOf(Fixture f) {
        return jdbc.queryForObject("SELECT id FROM dispute WHERE campaign_id = ?", Long.class, f.campaign());
    }

    private Map<String, Object> disputeRow(long dispute) {
        return jdbc.queryForMap("SELECT * FROM dispute WHERE id = ?", dispute);
    }

    private List<Map<String, Object>> settlementRows(Fixture f) {
        return jdbc.queryForList("SELECT * FROM escrow_dispute_settlement WHERE escrow_id = ?", f.escrow());
    }

    private List<Map<String, Object>> refundRows(Fixture f) {
        return jdbc.queryForList("SELECT * FROM escrow_refund_operation WHERE escrow_id = ?", f.escrow());
    }

    private String campaignStatus(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign());
    }

    private String escrowStatus(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM escrow_payment WHERE id = ?", String.class, f.escrow());
    }

    private int commands(String type, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = ? AND payload->>'campaignId' = ?",
                Integer.class, type, Long.toString(f.campaign()));
    }

    private int audits(String action, long disputeId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_type = 'dispute' "
                + "AND entity_id = ?", Integer.class, action, disputeId);
    }

    private static Object attempt(Callable<Object> work) {
        try {
            return work.call();
        } catch (Exception e) {
            return e;
        }
    }

    private static Object get(Future<Object> future) {
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record Fixture(long brand, long creator, long campaign, long escrow, long submission, long admin,
                           long otherAdmin) {
    }
}
