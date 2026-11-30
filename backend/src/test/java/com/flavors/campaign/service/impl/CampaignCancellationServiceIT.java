package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.flavors.support.CampaignReviewApiAssertions.assertIneligible;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.dto.CancelCampaignResponse;
import com.flavors.campaign.dto.CancellationOptionsResponse;
import com.flavors.campaign.dto.PostingExtensionResponse;
import com.flavors.campaign.entity.Campaign.MoneyOutcome;
import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.campaign.service.AdminPaymentMonitoringService;
import com.flavors.campaign.service.CampaignCancellationService;
import com.flavors.campaign.service.CampaignCancellationService.Side;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.contracts.events.v1.ProofSubmissionSubmittedV1;
import com.flavors.exception.CampaignCancellationException;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.IdempotencyConflictException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.dto.EscrowResponse;
import com.flavors.payment.service.CreatorPaymentReadService;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.OutboxWriter;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * UC-F9.1 / EEC-55, the stage rules end to end against a real database: TC-F9.1.1 to TC-F9.1.4, the warning, the record of
 * every cancellation (FR-F9.5), the one extension of the posting date, and the refund through both real consumers.
 *
 * <p>Dates are set a few days either side of today, never at the edge, because the service reads the Beirut date and the
 * database the server's: the exact boundaries are in {@link CancellationRulesTest}.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "flavors.whish.mode=demo")
@AutoConfigureMockMvc
class CampaignCancellationServiceIT {

    @Autowired CampaignCancellationService cancellations;
    @Autowired AdminCampaignService adminCampaigns;
    @Autowired AdminPaymentMonitoringService monitoring;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired OutboxWriter outbox;
    @Autowired InProcessBus bus;
    @Autowired CreatorPaymentReadService creatorPayments;
    @Autowired MockMvc mvc;

    @BeforeEach
    void settle() {
        bus.reset();
        bus.drain();
    }

    // ---- TC-F9.1.1 creator has not accepted: Karim cancels, not charged ----------------------------------------------

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"AWAITING_CREATOR_RESPONSE", "COUNTERED", "DRAFT"})
    void theBrandCancelsBeforeTheCreatorAcceptsAndNothingIsChargedOrCommanded(Status status) {
        Fixture f = fixture(status, 3, 10, false);

        CancelCampaignResponse response = cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), key());
        bus.drain();

        assertThat(response.status()).isEqualTo("CANCELLED");
        assertThat(response.stage()).isEqualTo("BEFORE_ACCEPTANCE");
        assertThat(response.outcome()).isEqualTo("NO_CHARGE");
        assertThat(response.warningIssued()).isFalse();
        assertThat(response.refundPending()).isFalse();
        assertThat(status(f)).isEqualTo("CANCELLED");
        assertThat(commands(f)).isEmpty();
        assertThat(warnings(f.brand())).isZero();
        assertThat(cancellationRow(f)).containsEntry("stage", "BEFORE_ACCEPTANCE").containsEntry("outcome", "NO_CHARGE")
                .containsEntry("cancelled_by", f.brand());
        assertThat(audits("CAMPAIGN_CANCELLED", f)).isEqualTo(1); // FR-F9.5
        assertThat(jdbc.queryForObject("SELECT count(*) FROM escrow_payment WHERE campaign_id = ?", Integer.class,
                f.campaign())).as("nothing is charged").isZero();
    }

    @Test
    void theCreatorOnlyRejectsOrCountersARequestSheHasNotAcceptedAndCannotCancelIt() {
        Fixture f = fixture(Status.AWAITING_CREATOR_RESPONSE, 3, 10, false);

        assertThatThrownBy(() -> cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(), key()))
                .isInstanceOf(CampaignCancellationException.class).hasMessageContaining("rejecting");

        assertThat(status(f)).isEqualTo("AWAITING_CREATOR_RESPONSE");
        assertThat(rows("cancellation", f)).isZero();
        assertThat(commands(f)).isEmpty();
    }

    // ---- accepted but not paid ---------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Side.class)
    void eitherSideCancelsWhileTheBrandHasNotPaidTheCancellerIsWarnedAndPaymentClosesItsAttempts(Side side)
            throws Exception {
        Fixture f = fixture(Status.AWAITING_PAYMENT, 3, 10, false);

        CancelCampaignResponse response = cancellations.cancel(side, who(f, side), f.campaign(), key());

        assertThat(response.stage()).isEqualTo("BEFORE_WORK");
        assertThat(response.outcome()).isEqualTo("NO_CHARGE");
        assertThat(response.warningIssued()).isTrue();
        assertThat(response.refundPending()).isFalse();
        assertThat(status(f)).isEqualTo("CANCELLED");
        assertThat(commands(f)).containsExactly("payment.cmd.close-payment-window");
        assertThat(jdbc.queryForObject("SELECT payload->>'reason' FROM outbox WHERE type = 'payment.cmd.close-payment-window' "
                + "AND payload->>'campaignId' = ?", String.class, Long.toString(f.campaign()))).isEqualTo("CANCELLED");
        assertThat(warnings(who(f, side))).isEqualTo(1);
        assertThat(warnings(who(f, other(side)))).isZero();
        bus.drain();
        assertIneligible(mvc, f.brand(), f.campaign());
    }

    @Test
    void removingAnUnpaidCampaignDoesNotEnableReviews() throws Exception {
        Fixture f = fixture(Status.AWAITING_PAYMENT, 3, 10, false);

        adminCampaigns.remove(f.campaign(), user("ADMIN"), "Rules violation");
        bus.drain();

        assertThat(status(f)).isEqualTo("REMOVED");
        assertIneligible(mvc, f.brand(), f.campaign());
    }

    // ---- TC-F9.1.2 accepted, paid, work not started: either side cancels --------------------------------------------

    @ParameterizedTest
    @EnumSource(Side.class)
    void eitherSideCancelsAPaidCampaignBeforeWorkStartsTheBrandIsFullyRefundedAndTheCancellerIsWarned(Side side)
            throws Exception {
        Fixture f = fixture(Status.ACTIVE, 3, 10, true);
        long versionBefore = version(f);

        CancelCampaignResponse response = cancellations.cancel(side, who(f, side), f.campaign(), key());

        assertThat(response.status()).isEqualTo("CANCELLED");
        assertThat(response.stage()).isEqualTo("BEFORE_WORK");
        assertThat(response.outcome()).isEqualTo("FULL_REFUND");
        assertThat(response.warningIssued()).isTrue();
        assertThat(response.refundPending()).isTrue();
        // Campaign decided; the money is a command carrying the whole escrow and the campaign's new version (S6).
        assertThat(version(f)).isEqualTo(versionBefore + 1);
        Map<String, Object> command = jdbc.queryForMap("SELECT payload::text AS payload, state_version FROM outbox "
                + "WHERE type = 'payment.cmd.refund-escrow' AND payload->>'campaignId' = ?", Long.toString(f.campaign()));
        assertThat(command.get("payload").toString()).contains("\"reason\": \"CANCELLED_BEFORE_WORK\"")
                .contains("\"amountCents\": 65000").contains("\"cancellationId\": " + response.cancellationId());
        assertThat(command.get("state_version")).isEqualTo(versionBefore + 1);
        assertThat(commands(f)).containsExactly("payment.cmd.refund-escrow");
        // The warning is on the canceller's profile and only theirs.
        assertThat(warnings(who(f, side))).isEqualTo(1);
        assertThat(warnings(who(f, other(side)))).isZero();
        // FR-F9.5: the cancellation and its outcome are recorded, in a row and in the audit trail.
        assertThat(cancellationRow(f)).containsEntry("stage", "BEFORE_WORK").containsEntry("outcome", "FULL_REFUND")
                .containsEntry("cancelled_by", who(f, side));
        assertThat(audits("CAMPAIGN_CANCELLED", f)).isEqualTo(1);
        assertThat(audits("PROFILE_WARNING_ISSUED", f)).isEqualTo(1);
        assertThat(notifications("CAMPAIGN_CANCELLED", f)).isEqualTo(2);
        // The refund has not been confirmed yet: the outcome is not final.
        assertThat(moneyOutcome(f)).isNull();
        var pendingPayment = monitoring.get(f.campaign(), 0, 20).payment();
        assertThat(pendingPayment.paymentStatus()).isEqualTo(AdminPaymentMonitoringService.Status.REFUND_PENDING);
        assertThat(pendingPayment.moneyOutcome()).isNull();
        assertThat(pendingPayment.escrow().refunds().authorizedCount()).isZero();
        var pending = creatorPayments.get(f.creator(), f.campaign());
        assertThat(pending.cancellationRefundRequested()).isTrue();
        assertThat(pending.escrow().status()).isEqualTo(EscrowStatus.HELD);
        assertThat(pending.escrow().refundedCents()).isZero();
        assertThat(pending.escrow().refundStatus()).isNull();
        assertThat(pending.escrow().moneyOutcome()).isNull();
        assertIneligible(mvc, f.brand(), f.campaign());

        assertRefundAndReplay(f, "CANCELLED_BEFORE_WORK");
        var confirmedPayment = monitoring.get(f.campaign(), 0, 20).payment();
        assertThat(confirmedPayment.moneyOutcome()).isEqualTo(MoneyOutcome.REFUNDED);
        assertThat(confirmedPayment.paymentStatus()).isEqualTo(AdminPaymentMonitoringService.Status.REFUNDED);
        assertThat(confirmedPayment.refundPending()).isFalse();
        assertIneligible(mvc, f.brand(), f.campaign());
    }

    @Test
    void theRefundConfirmationAgainChangesNothing() {
        Fixture f = fixture(Status.ACTIVE, 3, 10, true);
        cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), key());
        bus.drain();
        executeRefund(f);
        long version = version(f);

        bus.redeliver(jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = 'payment.escrow-refunded' "
                + "AND payload->>'campaignId' = ?", String.class, Long.toString(f.campaign())));
        // And the same fact under another message id (a payment replica that refunds again would be a bug, but campaign
        // must still not apply it twice).
        tx.executeWithoutResult(s -> outbox.write(PaymentEscrowRefundedV1.TYPE, PaymentEscrowRefundedV1.VERSION,
                "escrow_payment", Long.toString(f.escrow()), null, new PaymentEscrowRefundedV1(
                        f.campaign(), f.escrow(), 65000, "CANCELLED_BEFORE_WORK", Instant.now())));
        bus.drain();

        assertThat(version(f)).isEqualTo(version);
        assertThat(moneyOutcome(f)).isEqualTo("REFUNDED");
        assertThat(audits("CAMPAIGN_REFUND_CONFIRMED", f)).isEqualTo(1);
        assertThat(bus.deadLetters()).isEmpty();
    }

    @Test
    void aRefundForTheWrongAmountOrAnUncancelledCampaignIsParkedNotApplied() {
        Fixture active = fixture(Status.ACTIVE, 3, 10, true);
        tx.executeWithoutResult(s -> outbox.write("payment.escrow-refunded", 1, "escrow_payment",
                Long.toString(active.escrow()), null, new com.flavors.contracts.events.v1.PaymentEscrowRefundedV1(
                        active.campaign(), active.escrow(), 65000, "CANCELLED_BEFORE_WORK", java.time.Instant.now())));
        bus.drain();

        assertThat(moneyOutcome(active)).isNull();
        assertThat(status(active)).isEqualTo("ACTIVE");
        assertThat(bus.deadLetters()).as("an alert, not a silent drop").hasSize(1);
    }

    // ---- TC-F9.1.3 work started: the case goes to the dispute process (EEC-54, TC-F8.1.2) --------------------------

    @ParameterizedTest
    @EnumSource(Side.class)
    void afterTheStartDateEitherSidesCancelOpensTheDisputeInsteadOfCancelling(Side side) {
        Fixture f = fixture(Status.ACTIVE, -3, 10, true);
        long versionBefore = version(f);
        String key = key();

        CancelCampaignResponse response = cancellations.cancel(side, who(f, side), f.campaign(), key);

        assertThat(response.status()).isEqualTo("DISPUTED");
        assertThat(response.stage()).isEqualTo("WORK_STARTED");
        assertThat(response.outcome()).isEqualTo("DISPUTE_OPENED");
        assertThat(response.refundPending()).isFalse();
        assertThat(response.warningIssued()).isFalse();
        // The same request again (a retry) is answered the same and changes nothing.
        assertThat(cancellations.cancel(side, who(f, side), f.campaign(), key)).isEqualTo(response);
        bus.drain();

        assertThat(status(f)).isEqualTo("DISPUTED");
        assertThat(version(f)).as("one dispute, one version bump").isEqualTo(versionBefore + 1);
        assertThat(commands(f)).as("a freeze, no refund: the dispute decides the money").containsExactly(
                "payment.cmd.freeze-escrow");
        assertThat(cancellationRow(f)).containsEntry("stage", "WORK_STARTED").containsEntry("outcome", "DISPUTE_OPENED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dispute WHERE campaign_id = ? AND origin = 'CANCELLATION' "
                + "AND opened_by = ?", Integer.class, f.campaign(), who(f, side))).isEqualTo(1);
        assertThat(warnings(who(f, side))).isZero();
        assertThat(audits("CAMPAIGN_CANCELLATION_DISPUTED", f)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT details->>'workStartedBecause' FROM audit_log WHERE action = "
                + "'CAMPAIGN_CANCELLATION_DISPUTED' AND entity_id = ?", String.class, f.campaign()))
                .isEqualTo("START_DATE_PASSED");
        // A new click (a new key) on a campaign already in the dispute process is refused, and opens nothing more.
        assertThatThrownBy(() -> cancellations.cancel(side, who(f, side), f.campaign(), key()))
                .isInstanceOf(CampaignCancellationException.class).hasMessageContaining("dispute process");
        assertThat(rows("cancellation", f)).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(Side.class)
    void aSubmittedProofIsWorkStartedEvenBeforeTheStartDate(Side side) {
        Fixture f = fixture(Status.PROOF_SUBMITTED, 3, 10, true);

        CancelCampaignResponse response = cancellations.cancel(side, who(f, side), f.campaign(), key());

        assertThat(response.outcome()).isEqualTo("DISPUTE_OPENED");
        assertThat(status(f)).isEqualTo("DISPUTED");
        assertThat(commands(f)).containsExactly("payment.cmd.freeze-escrow");
        assertThat(jdbc.queryForObject("SELECT details->>'workStartedBecause' FROM audit_log WHERE action = "
                + "'CAMPAIGN_CANCELLATION_DISPUTED' AND entity_id = ?", String.class, f.campaign()))
                .isEqualTo("PROOF_SUBMITTED");
    }

    // ---- TC-F9.1.4 no proof by the last posting date: cancel with a full refund, or extend once -----------------------

    @Test
    void noProofByTheLastPostingDateTheBrandCancelsFullyRefundedWithoutAWarning() {
        Fixture f = fixture(Status.ACTIVE, -10, -3, true);

        CancelCampaignResponse response = cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), key());

        assertThat(response.stage()).isEqualTo("NO_PROOF_BY_DEADLINE");
        assertThat(response.outcome()).isEqualTo("FULL_REFUND");
        assertThat(response.warningIssued()).isFalse();
        assertThat(commands(f)).containsExactly("payment.cmd.refund-escrow");
        assertThat(jdbc.queryForObject("SELECT payload->>'reason' FROM outbox WHERE type = 'payment.cmd.refund-escrow' "
                + "AND payload->>'campaignId' = ?", String.class, Long.toString(f.campaign())))
                .isEqualTo("NO_PROOF_BY_DEADLINE");
        assertThat(warnings(f.brand())).isZero();
        assertThat(cancellationRow(f)).containsEntry("stage", "NO_PROOF_BY_DEADLINE").containsEntry("outcome", "FULL_REFUND");

        assertRefundAndReplay(f, "NO_PROOF_BY_DEADLINE");
    }

    @Test
    void theBrandExtendsThePostingDateOnceAndTheSecondExtensionIsRefused() {
        Fixture f = fixture(Status.ACTIVE, -10, -3, true);
        LocalDate newDate = LocalDate.now().plusDays(5);

        PostingExtensionResponse response = cancellations.extendPostingDate(f.brand(), f.campaign(), newDate);

        assertThat(response.lastPostingDate()).isEqualTo(newDate);
        assertThat(response.postingExtensionUsed()).isTrue();
        assertThat(jdbc.queryForObject("SELECT last_posting_date FROM campaign WHERE id = ?", LocalDate.class,
                f.campaign())).isEqualTo(newDate);
        assertThat(audits("POSTING_DATE_EXTENDED", f)).isEqualTo(1);
        assertThat(notifications("POSTING_DATE_EXTENDED", f)).isEqualTo(1);
        // Only one extension is allowed, however late the new date also passes (here: forced into the past again).
        jdbc.update("UPDATE campaign SET last_posting_date = current_date - 2 WHERE id = ?", f.campaign());
        assertThatThrownBy(() -> cancellations.extendPostingDate(f.brand(), f.campaign(), LocalDate.now().plusDays(4)))
                .isInstanceOf(CampaignCancellationException.class).hasMessageContaining("already extended");
        assertThat(audits("POSTING_DATE_EXTENDED", f)).isEqualTo(1);
        // And once extended and past the date again, the brand can still choose the full refund.
        assertThat(cancellations.options(Side.BRAND, f.brand(), f.campaign()).canExtendPosting()).isFalse();
        assertThat(cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), key()).stage())
                .isEqualTo("NO_PROOF_BY_DEADLINE");
    }

    @Test
    void anExtendedCampaignIsNotPastItsDeadlineAnymoreSoACancelGoesToTheDisputeProcess() {
        Fixture f = fixture(Status.ACTIVE, -10, -3, true);
        cancellations.extendPostingDate(f.brand(), f.campaign(), LocalDate.now().plusDays(5));

        assertThat(cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), key()).outcome())
                .isEqualTo("DISPUTE_OPENED");
        assertThat(status(f)).isEqualTo("DISPUTED");
        assertThat(commands(f)).containsExactly("payment.cmd.freeze-escrow");
    }

    @Test
    void theExtensionIsOnlyForACampaignWaitingForProofPastItsDate() {
        Fixture early = fixture(Status.ACTIVE, -1, 10, true); // the date has not passed
        Fixture proof = fixture(Status.PROOF_SUBMITTED, -10, -3, true);
        Fixture unpaid = fixture(Status.AWAITING_PAYMENT, 3, 10, false);

        for (Fixture f : List.of(early, proof, unpaid)) {
            assertThatThrownBy(() -> cancellations.extendPostingDate(f.brand(), f.campaign(), LocalDate.now().plusDays(3)))
                    .isInstanceOf(CampaignCancellationException.class).hasMessageContaining("no proof arrived");
        }
    }

    @Test
    void theNewPostingDateMustBeAfterTodayAndWithinTwoWeeks() {
        Fixture f = fixture(Status.ACTIVE, -10, -3, true);

        assertThatThrownBy(() -> cancellations.extendPostingDate(f.brand(), f.campaign(), LocalDate.now().minusDays(1)))
                .isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> cancellations.extendPostingDate(f.brand(), f.campaign(), LocalDate.now().plusDays(60)))
                .isInstanceOf(ValidationFailedException.class);
        assertThat(jdbc.queryForObject("SELECT posting_extension_used FROM campaign WHERE id = ?", Boolean.class,
                f.campaign())).isFalse();
    }

    @Test // T18, the cancel half: proof arrives after the cancellation, and is refused (the submission then compensates)
    void aProofSubmittedAfterTheCancellationIsRefusedAndTheCampaignStaysCancelled() {
        Fixture f = fixture(Status.ACTIVE, 3, 10, true);
        cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(), key());
        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, f.campaign());

        tx.executeWithoutResult(s -> outbox.write(ProofSubmissionSubmittedV1.TYPE, 1, "proof_submission",
                String.valueOf(submission), null,
                new ProofSubmissionSubmittedV1(f.campaign(), submission, 1, f.creator(), Instant.now())));
        bus.drain();

        assertThat(status(f)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT current_submission_id FROM campaign WHERE id = ?", Long.class, f.campaign()))
                .isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'campaign.proof-submission-refused' "
                + "AND payload->>'campaignId' = ?", Integer.class, Long.toString(f.campaign()))).isEqualTo(1);
        assertThat(audits("PROOF_SUBMISSION_REFUSED", f)).isEqualTo(1);
        assertThat(bus.deadLetters()).isEmpty();
    }

    // ---- who may ask, idempotency, the read ------------------------------------------------------------------------

    @Test
    void anotherBrandOrAnUnrelatedCreatorSeesNoSuchCampaign() {
        Fixture f = fixture(Status.ACTIVE, 3, 10, true);
        Fixture other = fixture(Status.ACTIVE, 3, 10, true);

        assertThatThrownBy(() -> cancellations.cancel(Side.BRAND, other.brand(), f.campaign(), key()))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> cancellations.cancel(Side.CREATOR, other.creator(), f.campaign(), key()))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> cancellations.extendPostingDate(other.brand(), f.campaign(), LocalDate.now().plusDays(2)))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> cancellations.options(Side.BRAND, other.brand(), f.campaign()))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThat(status(f)).isEqualTo("ACTIVE");
    }

    @Test
    void aDraftIsNotVisibleToItsCreator() {
        Fixture f = fixture(Status.DRAFT, 3, 10, false);

        assertThatThrownBy(() -> cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(), key()))
                .isInstanceOf(CampaignNotFoundException.class);
    }

    @Test
    void aRetryWithTheSameKeyReturnsTheSameAnswerAndChangesNothingTwice() {
        Fixture f = fixture(Status.ACTIVE, 3, 10, true);
        String key = key();

        CancelCampaignResponse first = cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(), key);
        CancelCampaignResponse second = cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(), key);

        assertThat(second).isEqualTo(first);
        assertThat(rows("cancellation", f)).isEqualTo(1);
        assertThat(commands(f)).containsExactly("payment.cmd.refund-escrow");
        assertThat(warnings(f.creator())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign()))
                .isEqualTo(1L);
    }

    @Test
    void aNewKeyOnACancelledCampaignIsRefusedAndTheKeyCannotBeReusedForAnotherCampaign() {
        Fixture f = fixture(Status.ACTIVE, 3, 10, true);
        Fixture other = fixture(Status.ACTIVE, 3, 10, true);
        String key = key();
        cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), key);

        assertThatThrownBy(() -> cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), key()))
                .isInstanceOf(CampaignCancellationException.class).hasMessageContaining("already cancelled");
        assertThatThrownBy(() -> cancellations.cancel(Side.BRAND, f.brand(), other.campaign(), key))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThat(status(other)).isEqualTo("ACTIVE");
    }

    @Test
    void aCancelNeedsAnIdempotencyKey() {
        Fixture f = fixture(Status.ACTIVE, 3, 10, true);

        assertThatThrownBy(() -> cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), null))
                .isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> cancellations.cancel(Side.BRAND, f.brand(), f.campaign(), "  "))
                .isInstanceOf(ValidationFailedException.class);
        assertThat(status(f)).isEqualTo("ACTIVE");
    }

    @Test
    void theReadSaysWhatACancelWouldDoAndHowACancelledCampaignEnded() {
        Fixture paid = fixture(Status.ACTIVE, 3, 10, true);
        Fixture started = fixture(Status.ACTIVE, -3, 10, true);
        Fixture late = fixture(Status.ACTIVE, -10, -3, true);

        CancellationOptionsResponse before = cancellations.options(Side.CREATOR, paid.creator(), paid.campaign());
        assertThat(before.canCancel()).isTrue();
        assertThat(before.stage()).isEqualTo("BEFORE_WORK");
        assertThat(before.outcome()).isEqualTo("FULL_REFUND");
        assertThat(before.warnsCanceller()).isTrue();
        assertThat(before.cancellation()).isNull();

        CancellationOptionsResponse dispute = cancellations.options(Side.BRAND, started.brand(), started.campaign());
        assertThat(dispute.canCancel()).as("cancelling is allowed: it opens a dispute").isTrue();
        assertThat(dispute.stage()).isEqualTo("WORK_STARTED");
        assertThat(dispute.outcome()).isEqualTo("DISPUTE_OPENED");
        assertThat(dispute.warnsCanceller()).isFalse();
        assertThat(dispute.blockedReason()).contains("opens a dispute");
        assertThat(dispute.canExtendPosting()).isFalse();

        CancellationOptionsResponse noProof = cancellations.options(Side.BRAND, late.brand(), late.campaign());
        assertThat(noProof.canCancel()).isTrue();
        assertThat(noProof.stage()).isEqualTo("NO_PROOF_BY_DEADLINE");
        assertThat(noProof.canExtendPosting()).isTrue();
        assertThat(cancellations.options(Side.CREATOR, late.creator(), late.campaign()).canExtendPosting()).isFalse();

        cancellations.cancel(Side.CREATOR, paid.creator(), paid.campaign(), key());
        CancellationOptionsResponse after = cancellations.options(Side.BRAND, paid.brand(), paid.campaign());
        assertThat(after.canCancel()).isFalse();
        assertThat(after.cancellation().cancelledBy()).isEqualTo("CREATOR");
        assertThat(after.cancellation().stage()).isEqualTo("BEFORE_WORK");
        assertThat(after.cancellation().refunded()).isFalse();
        bus.drain();
        executeRefund(paid);
        assertThat(cancellations.options(Side.BRAND, paid.brand(), paid.campaign()).cancellation().refunded()).isTrue();
    }

    @Test
    void theWarningsOnAProfileListTheCancelledCampaigns() {
        Fixture f = fixture(Status.ACTIVE, 3, 10, true);
        cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(), key());

        assertThat(cancellations.warnings(f.creator())).singleElement()
                .satisfies(w -> assertThat(w.campaignId()).isEqualTo(f.campaign()));
        assertThat(cancellations.warnings(f.brand())).isEmpty();
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    enum Status { DRAFT, AWAITING_CREATOR_RESPONSE, COUNTERED, AWAITING_PAYMENT, ACTIVE, PROOF_SUBMITTED }

    private record Fixture(long brand, long creator, long campaign, long escrow) {
    }

    private static long who(Fixture f, Side side) {
        return side == Side.BRAND ? f.brand() : f.creator();
    }

    private static Side other(Side side) {
        return side == Side.BRAND ? Side.CREATOR : Side.BRAND;
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    /**
     * @param startOffset       days from today to the start date (negative: it has passed)
     * @param lastPostingOffset days from today to the last posting date
     * @param escrow            a held escrow of the agreed price, as activation leaves it
     */
    private Fixture fixture(Status status, int startOffset, int lastPostingOffset, boolean escrow) {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'Karim', '1')",
                brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Lara', 'Burgers', 'Beirut', 1000, 5000)", creator);
        boolean accepted = status == Status.AWAITING_PAYMENT || status == Status.ACTIVE || status == Status.PROOF_SUBMITTED;
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Cancel me', ?, 50000, ?, current_date + ?, current_date + ?,
                        CASE WHEN ? = 'DRAFT' THEN NULL ELSE now() - interval '2 days' END,
                        CASE WHEN ? THEN now() - interval '1 day' END,
                        CASE WHEN ? THEN now() + interval '2 days' END)
                RETURNING id
                """, Long.class, brand, creator, status.name(), accepted ? 65000L : null, startOffset, lastPostingOffset,
                status.name(), accepted, accepted);
        long escrowId = 0;
        if (escrow) {
            escrowId = jdbc.queryForObject("INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, "
                    + "provider, status, held_at) VALUES (?, ?, 65000, 'DEMO', 'HELD', now()) RETURNING id",
                    Long.class, campaign, creator);
            long charge = jdbc.queryForObject("""
                    INSERT INTO payment_transaction (escrow_id, type, status, amount_cents, provider_ref,
                                                     activation_outcome)
                    VALUES (?, 'CHARGE', 'SUCCEEDED', 65000, ?, 'ACTIVATED') RETURNING id
                    """, Long.class, escrowId, "demo-charge-" + UUID.randomUUID());
            jdbc.update("UPDATE campaign SET activated_charge_txn_id = ? WHERE id = ?", charge, campaign);
        }
        if (status == Status.PROOF_SUBMITTED) {
            long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, "
                    + "submitted_at) VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, campaign);
            jdbc.update("UPDATE campaign SET current_submission_id = ?, current_submission_round = 1, "
                    + "proof_review_deadline = now() + interval '5 days' WHERE id = ?", submission, campaign);
        }
        return new Fixture(brand, creator, campaign, escrowId);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private String status(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign());
    }

    private long version(Fixture f) {
        return jdbc.queryForObject("SELECT state_version FROM campaign WHERE id = ?", Long.class, f.campaign());
    }

    private String moneyOutcome(Fixture f) {
        return jdbc.queryForObject("SELECT money_outcome FROM campaign WHERE id = ?", String.class, f.campaign());
    }

    @Autowired com.flavors.payment.service.EscrowSettlementService refundExecutor;

    private void executeRefund(Fixture f) {
        long operation = jdbc.queryForObject("SELECT id FROM escrow_refund_operation WHERE escrow_id = ?",
                Long.class, f.escrow());
        assertThat(refundExecutor.processRefund(operation)).isTrue();
        bus.drain();
    }

    private void assertRefundAndReplay(Fixture f, String reason) {
        bus.drain();
        assertThat(jdbc.queryForMap("SELECT reason, status, amount_cents FROM escrow_refund_operation WHERE escrow_id = ?",
                f.escrow())).containsEntry("reason", reason).containsEntry("status", "AUTHORIZED")
                .containsEntry("amount_cents", 65_000L);
        assertThat(moneyOutcome(f)).isNull();
        executeRefund(f);
        assertRefund(f, reason);

        String commandId = jdbc.queryForObject("SELECT message_id::text FROM outbox WHERE type = ? "
                + "AND aggregate_id = ?", String.class, RefundEscrowV1.TYPE, Long.toString(f.campaign()));
        bus.redeliver(commandId);
        bus.drain();
        assertRefund(f, reason);
    }

    private void assertRefund(Fixture f, String reason) {
        assertThat(status(f)).isEqualTo("CANCELLED");
        assertThat(moneyOutcome(f)).isEqualTo("REFUNDED");
        var creatorEscrow = creatorPayments.get(f.creator(), f.campaign()).escrow();
        assertThat(creatorEscrow.status()).isEqualTo(EscrowStatus.REFUNDED);
        assertThat(creatorEscrow.moneyOutcome()).isEqualTo(EscrowResponse.MoneyOutcome.REFUNDED);
        assertThat(creatorEscrow.refundedCents()).isEqualTo(65_000);
        assertThat(creatorEscrow.creatorNetCents()).isNull();
        assertThat(jdbc.queryForMap("SELECT status, refunded_cents FROM escrow_payment WHERE id = ?", f.escrow()))
                .containsEntry("status", "REFUNDED").containsEntry("refunded_cents", 65_000L);
        assertThat(jdbc.queryForList("SELECT status, amount_cents FROM payment_transaction WHERE escrow_id = ? "
                + "AND type = 'REFUND'", f.escrow())).singleElement()
                .satisfies(refund -> assertThat(refund).containsEntry("status", "SUCCEEDED")
                        .containsEntry("amount_cents", 65_000L));
        assertThat(jdbc.queryForList("SELECT payload->>'reason' FROM outbox WHERE type = ? AND aggregate_id = ?",
                String.class, PaymentEscrowRefundedV1.TYPE, Long.toString(f.escrow()))).containsExactly(reason);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'ESCROW_REFUNDED' "
                + "AND entity_type = 'escrow_payment' AND entity_id = ?", Integer.class, f.escrow())).isEqualTo(1);
        assertThat(audits("CAMPAIGN_REFUND_CONFIRMED", f)).isEqualTo(1);
        assertThat(notifications("ESCROW_REFUNDED", f)).isEqualTo(2);
        assertThat(bus.deadLetters()).isEmpty();
        assertThat(bus.parked()).isEmpty();
    }

    /** The types of the commands campaign wrote for this campaign, in order. */
    private List<String> commands(Fixture f) {
        return jdbc.queryForList("SELECT type FROM outbox WHERE payload->>'campaignId' = ? AND type LIKE 'payment.cmd.%' "
                + "ORDER BY seq", String.class, Long.toString(f.campaign()));
    }

    private int warnings(long userId) {
        return jdbc.queryForObject("SELECT count(*) FROM profile_warning WHERE user_id = ?", Integer.class, userId);
    }

    private int rows(String table, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE campaign_id = ?", Integer.class, f.campaign());
    }

    private Map<String, Object> cancellationRow(Fixture f) {
        return jdbc.queryForMap("SELECT stage, outcome, cancelled_by FROM cancellation WHERE campaign_id = ?", f.campaign());
    }

    private int audits(String action, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_id = ? "
                + "AND entity_type = 'campaign'", Integer.class, action, f.campaign());
    }

    private int notifications(String type, Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM notification WHERE type = ? AND campaign_id = ?", Integer.class,
                type, f.campaign());
    }
}
