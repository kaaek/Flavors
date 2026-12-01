package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.dto.ProofReviewAgreementResponse;
import com.flavors.campaign.entity.CampaignDeliverable;
import com.flavors.campaign.enums.DeliverablePlatform;
import com.flavors.campaign.enums.DeliverableType;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.ProofReview;
import com.flavors.proof.entity.ProofSubmission;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.enums.ProofReviewDecision;
import com.flavors.campaign.enums.ProofReviewFollowUp;
import com.flavors.enums.Role;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.campaign.mapper.ProofReviewMapper;
import com.flavors.campaign.entity.Dispute;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.DisputeRepository;
import com.flavors.repository.NotificationRepository;
import com.flavors.campaign.repository.ProofReviewRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.payment.service.impl.PaymentFacadeImpl;
import com.flavors.proof.repository.ProofSubmissionRepository;
import com.flavors.proof.DbProofFacade;
import com.flavors.service.AuditLogger;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.platform.outbox.OutboxWriter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.BeanUtils;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

class ProofReviewServiceImplTest {

    private static final Instant NOW = Instant.parse("2026-11-07T08:00:00Z");
    private final CampaignRepository campaigns = mock(CampaignRepository.class);
    private final ProofSubmissionRepository submissions = mock(ProofSubmissionRepository.class);
    private final ProofReviewRepository reviews = mock(ProofReviewRepository.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final NotificationRepository notifications = mock(NotificationRepository.class);
    private final OutboxWriter writer = mock(OutboxWriter.class);
    private final CampaignOutbox outbox = new CampaignOutbox(writer);
    private final List<ProofReview> saved = new ArrayList<>();
    private final DisputeRepository disputes = mock(DisputeRepository.class);
    private final DisputeOpener disputeOpener = new DisputeOpener(campaigns, disputes, outbox, audit,
            mock(NotificationRepository.class));
    private final ProofReviewServiceImpl service = new ProofReviewServiceImpl(campaigns, new DbProofFacade(submissions), reviews,
        new ProofReviewMapper(), audit, outbox, disputeOpener, notifications, Clock.fixed(NOW, ZoneOffset.UTC));
    private Campaign campaign;
    private ProofSubmission submission;

    @BeforeEach
    void setUp() {
        campaign = BeanUtils.instantiateClass(Campaign.class);
        field(campaign, "id", 42L);
        field(campaign, "brandId", 9L);
        field(campaign, "creatorId", 7L);
        field(campaign, "status", CampaignStatus.PROOF_SUBMITTED);
        field(campaign, "proofReviewDeadline", NOW.plusSeconds(60));
        submission = submitted(5, 42, 1);
        field(campaign, "agreedPriceCents", 0L);
        when(campaigns.findByIdAndBrandIdForUpdate(42L, 9L)).thenReturn(Optional.of(campaign));
        when(campaigns.findById(42L)).thenReturn(Optional.of(campaign));
        when(submissions.findById(5L)).thenReturn(Optional.of(submission));
        when(submissions.findFirstByCampaignIdAndStatusOrderByRoundDesc(anyLong(), any()))
                .thenAnswer(ignored -> Optional.of(submission));
        when(reviews.findBySubmissionId(anyLong())).thenAnswer(call -> saved.stream()
                .filter(review -> review.getSubmissionId().equals(call.getArgument(0))).findFirst());
        when(reviews.findByCampaignId(42L)).thenAnswer(ignored -> List.copyOf(saved));
        when(disputes.saveAndFlush(any(Dispute.class))).thenAnswer(call -> {
            Dispute dispute = call.getArgument(0);
            field(dispute, "id", 77L);
            return dispute;
        });
        when(reviews.saveAndFlush(any(ProofReview.class))).thenAnswer(call -> {
            ProofReview review = call.getArgument(0);
            field(review, "id", 100L + saved.size());
            saved.add(review);
            return review;
        });
    }

    @Test
    void approvalRecordsTheDecisionAndRequiredPaymentFollowUpWithoutCompletingTheCampaign() {
        var result = service.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null));

        assertThat(result.decision()).isEqualTo(ProofReviewDecision.APPROVED);
        assertThat(saved.getFirst().getDecidedBy()).isEqualTo(9);
        assertThat(result.decidedAt()).isEqualTo(NOW);
        assertThat(result.requiredFollowUp()).isEqualTo(ProofReviewFollowUp.RELEASE_PAYMENT);
        assertThat(campaign.getStatus()).isEqualTo(CampaignStatus.PROOF_SUBMITTED);
        assertThat(campaign.getProofReviewDeadline()).isNull();
        verify(audit).record("PROOF_APPROVED", "proof_review", 100L,
                java.util.Map.of("campaignId", 42L, "submissionId", 5L, "round", 1));
        // Campaign decided: the release is authorized (irrevocably) and payment is commanded, in this transaction.
        assertThat(campaign.isReleaseAuthorized()).isTrue();
        assertThat(campaign.getReleaseReviewId()).isEqualTo(100L);
        assertThat(campaign.getReleaseSubmissionId()).isEqualTo(5L);
        verify(writer).writeOnce(any(), eq(AuthorizeReleaseV1.TYPE), eq(1), eq("campaign"), eq("42"), eq(1L),
                eq(new AuthorizeReleaseV1(42L, 5L, 100L, "APPROVAL", 0, NOW, 1)));
    }

    @Test
    void correctionsOpenTheNextRoundAndClearTheOldTimer() {
        var result = service.review(9, 42, 5, request(ProofReviewDecision.CORRECTIONS_REQUESTED, " Fix caption "));

        assertThat(result.reason()).isEqualTo("Fix caption");
        assertThat(result.requiredFollowUp()).isEqualTo(ProofReviewFollowUp.RESUBMIT_PROOF);
        assertThat(campaign.getStatus()).isEqualTo(CampaignStatus.CORRECTIONS_REQUESTED);
        assertThat(campaign.getCorrectionRoundsUsed()).isEqualTo(1);
        assertThat(campaign.currentProofRound()).isEqualTo(2);
        assertThat(campaign.getProofReviewDeadline()).isNull();
        assertThat(service.history(9, Role.BRAND, 42).availableDecisions()).isEmpty();
    }

    @Test
    void theSecondCorrectionRequestIsAllowed() {
        round(2);

        service.review(9, 42, 5, request(ProofReviewDecision.CORRECTIONS_REQUESTED, null));

        assertThat(campaign.getCorrectionRoundsUsed()).isEqualTo(2);
        assertThat(campaign.currentProofRound()).isEqualTo(3);
    }

    @Test
    void aThirdCorrectionRequestIsRefusedAndNotSaved() {
        round(3);

        assertThatThrownBy(() -> service.review(9, 42, 5,
                request(ProofReviewDecision.CORRECTIONS_REQUESTED, "Again")))
                .isInstanceOf(DeliveryProofConflictException.class).hasMessageContaining("Two correction rounds");

        assertThat(campaign.getCorrectionRoundsUsed()).isEqualTo(2);
        assertThat(service.history(9, Role.BRAND, 42).availableDecisions())
                .containsExactly(ProofReviewDecision.APPROVED, ProofReviewDecision.REJECTED);
        verify(reviews, never()).saveAndFlush(any());
        verifyNoInteractions(audit);
    }

    @ParameterizedTest
    @EnumSource(value = ProofReviewDecision.class, names = {"APPROVED", "REJECTED"})
    void approveOrRejectIsStillAllowedOnTheThirdSubmission(ProofReviewDecision decision) {
        round(3);

        assertThat(service.review(9, 42, 5, request(decision, "Final decision")).decision()).isEqualTo(decision);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "\t\n"})
    void rejectionNeedsAMeaningfulReason(String reason) {
        assertThatThrownBy(() -> service.review(9, 42, 5, request(ProofReviewDecision.REJECTED, reason)))
                .isInstanceOf(ValidationFailedException.class).hasMessageContaining("reason is required");

        assertThat(campaign.getProofReviewDeadline()).isNotNull();
        verify(reviews, never()).saveAndFlush(any());
        verifyNoInteractions(audit);
    }

    @Test
    void aRejectionOpensTheDisputeAndFreezesThePayment() {
        var result = service.review(9, 42, 5, request(ProofReviewDecision.REJECTED, "  Post was removed  "));

        assertThat(result.reason()).isEqualTo("Post was removed");
        assertThat(result.requiredFollowUp()).isEqualTo(ProofReviewFollowUp.FREEZE_PAYMENT_AND_OPEN_DISPUTE);
        // EEC-54, FR-F8.1: the rejection opens the dispute: DISPUTED, the review's reason kept, the freeze names the dispute.
        assertThat(campaign.getStatus()).isEqualTo(CampaignStatus.DISPUTED);
        assertThat(campaign.getProofReviewDeadline()).isNull();
        assertThat(campaign.isReleaseAuthorized()).isFalse();
        verify(disputes).saveAndFlush(any(Dispute.class));
        verify(writer).writeOnce(any(), eq(FreezeEscrowV1.TYPE), eq(1), eq("campaign"), eq("42"), eq(1L),
                eq(new FreezeEscrowV1(42L, "REJECTION", 77L, 100L, 1)));
    }

    @ParameterizedTest
    @EnumSource(ProofReviewDecision.class)
    void identicalRetriesReturnTheOriginalDecisionAndNeverRepeatItsEffects(ProofReviewDecision decision) {
        var original = service.review(9, 42, 5, request(decision, " Reason "));
        var retry = service.review(9, 42, 5, request(decision, "Reason"));

        assertThat(retry).isEqualTo(original);
        assertThat(saved).hasSize(1);
        assertThat(campaign.getCorrectionRoundsUsed())
                .isEqualTo(decision == ProofReviewDecision.CORRECTIONS_REQUESTED ? 1 : 0);
        verify(reviews, times(1)).saveAndFlush(any());
        // The decision's audit row, plus one for the release authorization of an approval or the dispute a rejection opens; the retry adds none.
        verify(audit, times(decision == ProofReviewDecision.APPROVED || decision == ProofReviewDecision.REJECTED ? 2 : 1))
                .record(any(), any(), any(), any());
        // A retry writes no second command: the first one was written in the decision's own transaction.
        verify(writer, times(decision == ProofReviewDecision.APPROVED || decision == ProofReviewDecision.REJECTED ? 1 : 0))
                .writeOnce(any(), any(), anyInt(), any(), any(), any(), any());
    }

    @Test
    void aRecordedDecisionCannotBeReplaced() {
        service.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null));

        assertThatThrownBy(() -> service.review(9, 42, 5, request(ProofReviewDecision.REJECTED, "Changed mind")))
                .isInstanceOf(DeliveryProofConflictException.class).hasMessageContaining("different decision");
        assertThat(saved).hasSize(1);
    }

    @Test
    void anotherBrandCannotReadOrDecideOnThisCampaign() {
        assertThatThrownBy(() -> service.review(10, 42, 5, request(ProofReviewDecision.APPROVED, null)))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        assertThatThrownBy(() -> service.history(10, Role.BRAND, 42))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        assertThatThrownBy(() -> service.history(8, Role.CREATOR, 42))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        verify(campaigns).findByIdAndBrandIdForUpdate(42L, 10L);
        verify(campaigns, never()).findByIdForUpdate(anyLong());
        verifyNoInteractions(reviews, audit, submissions);
    }

    @Test
    void decisionAndCampaignUpdateUsePostgresMicrosecondPrecision() {
        Clock preciseClock = Clock.fixed(Instant.parse("2026-11-07T08:00:00.123456789Z"), ZoneOffset.UTC);
        var preciseService = new ProofReviewServiceImpl(campaigns, new DbProofFacade(submissions), reviews,
                new ProofReviewMapper(), audit, outbox, disputeOpener, notifications, preciseClock);

        var result = preciseService.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null));

        Instant expected = Instant.parse("2026-11-07T08:00:00.123456Z");
        assertThat(result.decidedAt()).isEqualTo(expected);
        assertThat(saved.getFirst().getDecidedAt()).isEqualTo(expected);
        assertThat(ReflectionTestUtils.getField(campaign, "updatedAt")).isEqualTo(expected);
    }

    @Test
    void creatorsAndAdminsCanReadTheDecisionAndReasonButCannotReviewThroughHistory() {
        service.review(9, 42, 5, request(ProofReviewDecision.CORRECTIONS_REQUESTED, "Add the agreed caption"));

        var creator = service.history(7, Role.CREATOR, 42);
        var admin = service.history(11, Role.ADMIN, 42);
        assertThat(creator.reviews()).singleElement().satisfies(review ->
                assertThat(review.reason()).isEqualTo("Add the agreed caption"));
        assertThat(admin.reviews()).isEqualTo(creator.reviews());
        assertThat(creator.availableDecisions()).isEmpty();
        assertThat(admin.availableDecisions()).isEmpty();
    }

    @Test
    void manualReviewIncludesTheAgreedPlatformDeliverablesAndDates() {
        field(campaign, "startDate", java.time.LocalDate.of(2026, 11, 1));
        field(campaign, "lastPostingDate", java.time.LocalDate.of(2026, 11, 8));
        field(campaign, "contentRequirements", "Mention the branch");
        field(campaign, "screenshotsRequired", true);
        field(campaign, "deliverables", new ArrayList<>(List.of(
                new CampaignDeliverable(DeliverablePlatform.INSTAGRAM, DeliverableType.REEL, 2))));

        assertThat(service.history(9, Role.BRAND, 42).agreement()).isEqualTo(new ProofReviewAgreementResponse(
                java.time.LocalDate.of(2026, 11, 1), java.time.LocalDate.of(2026, 11, 8), "Mention the branch", true,
                List.of(new ProofReviewAgreementResponse.Deliverable(DeliverablePlatform.INSTAGRAM,
                        DeliverableType.REEL, 2))));
    }

    @Test
    void aCampaignStillInDraftShowsTheCreatorNothingNotEvenTheAgreement() {
        field(campaign, "status", CampaignStatus.DRAFT);
        field(campaign, "contentRequirements", "Not for the creator yet");

        assertThatThrownBy(() -> service.history(7, Role.CREATOR, 42))
                .isInstanceOf(DeliveryProofNotFoundException.class);
    }

    @Test
    void aDraftCannotBeReviewed() {
        submission = new ProofSubmission(42, 1);
        field(submission, "id", 5L);
        when(submissions.findById(5L)).thenReturn(Optional.of(submission));

        assertThatThrownBy(() -> service.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null)))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        verifyNoInteractions(reviews, audit);
    }

    @Test
    void aSubmissionIdFromAnotherCampaignCannotBeReviewed() {
        when(submissions.findById(5L)).thenReturn(Optional.of(submitted(5, 99, 1)));

        assertThatThrownBy(() -> service.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null)))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        verifyNoInteractions(reviews, audit);
    }

    @Test
    void anEarlierUnreviewedVersionCannotBeDecidedAfterResubmission() {
        round(2);
        when(submissions.findById(4L)).thenReturn(Optional.of(submitted(4, 42, 1)));

        assertThatThrownBy(() -> service.review(9, 42, 4, request(ProofReviewDecision.APPROVED, null)))
                .isInstanceOf(DeliveryProofConflictException.class).hasMessageContaining("latest proof");
        verify(reviews, never()).saveAndFlush(any());
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "PROOF_SUBMITTED")
    void decisionsRequireACampaignAwaitingProofReview(CampaignStatus status) {
        field(campaign, "status", status);

        assertThatThrownBy(() -> service.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null)))
                .isInstanceOf(DeliveryProofConflictException.class);
        verify(reviews, never()).saveAndFlush(any());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, -86400})
    void decisionsAtOrAfterTheDeadlineAreRefused(long secondsUntilDeadline) {
        field(campaign, "proofReviewDeadline", NOW.plusSeconds(secondsUntilDeadline));

        assertThatThrownBy(() -> service.review(9, 42, 5, request(ProofReviewDecision.REJECTED, "Late")))
                .isInstanceOf(DeliveryProofConflictException.class).hasMessage("The five-day review period has ended.");
        assertThat(service.history(9, Role.BRAND, 42).availableDecisions()).isEmpty();
        verify(reviews, never()).saveAndFlush(any());
    }

    @Test
    void anIdenticalRetryStillWorksAfterItsOriginalDeadline() {
        var result = service.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null));
        field(campaign, "proofReviewDeadline", NOW.minusSeconds(1));

        assertThat(service.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null))).isEqualTo(result);
    }

    @Test
    void aMissingDeadlineDoesNotAllowANewDecision() {
        field(campaign, "proofReviewDeadline", null);

        assertThatThrownBy(() -> service.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null)))
                .isInstanceOf(DeliveryProofConflictException.class);
    }

    @Test
    void blankDecisionsAndOverlongReasonsAreValidatedAtTheServiceBoundary() {
        assertThatThrownBy(() -> service.review(9, 42, 5, null))
                .isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> service.review(9, 42, 5, request(null, null)))
                .isInstanceOf(ValidationFailedException.class);
        assertThatThrownBy(() -> service.review(9, 42, 5, request(ProofReviewDecision.REJECTED, "x".repeat(2001))))
                .isInstanceOf(ValidationFailedException.class);
    }

    @Test
    void overdueCandidatesAreBoundedAndReadWithoutFinancialSideEffects() {
        when(campaigns.findOverdueProofCampaignIds(NOW, PageRequest.of(0, 100))).thenReturn(List.of(42L));

        assertThat(service.findOverdueCampaignIds()).containsExactly(42L);
        verifyNoInteractions(reviews, submissions, audit);
    }

    @Test
    void aNewSubmissionRestartsTheDeadlineFromItsOwnSubmissionTime() {
        service.review(9, 42, 5, request(ProofReviewDecision.CORRECTIONS_REQUESTED, null));
        Instant resubmitted = NOW.plus(Duration.ofDays(2));

        campaign.acceptProofSubmission(7, 2, resubmitted, resubmitted.plus(Duration.ofDays(5)));

        assertThat(campaign.getProofReviewDeadline()).isEqualTo(resubmitted.plus(Duration.ofDays(5)));
        assertThat(campaign.getStatus()).isEqualTo(CampaignStatus.PROOF_SUBMITTED);
    }

    // ---- Timer C (saga S3, trigger B): campaign decides alone, under its lock ----------------------------------------------

    private void overdue() {
        field(campaign, "currentSubmissionId", 5L);
        field(campaign, "currentSubmissionRound", (short) 1);
        field(campaign, "proofReviewDeadline", NOW);          // the deadline is this very instant
        when(campaigns.findByIdForUpdate(42L)).thenReturn(Optional.of(campaign));
    }

    @Test
    void exactDeadlineAuthorizesTheReleaseOnceWithoutABrandReviewAndCommandsPayment() {
        overdue();

        assertThat(service.authorizeOverdue(42L)).isTrue();

        assertThat(saved).isEmpty(); // Timer C writes no review row
        assertThat(campaign.getProofReviewDeadline()).isNull();
        assertThat(campaign.isReleaseAuthorized()).isTrue();
        assertThat(campaign.getReleaseSource()).isEqualTo(Campaign.ReleaseSource.TIMER_C);
        assertThat(campaign.getReleaseReviewId()).isNull();
        verify(writer).writeOnce(any(), eq(AuthorizeReleaseV1.TYPE), eq(1), eq("campaign"), eq("42"), eq(1L),
                eq(new AuthorizeReleaseV1(42L, 5L, null, "TIMER_C", 0, NOW, 1)));
        verify(audit).record(eq("ESCROW_RELEASE_AUTHORIZATION_REQUESTED"), eq("campaign"), eq(42L), any());
        assertThat(service.authorizeOverdue(42L)).isFalse(); // authorized already: a second run changes nothing
    }

    @Test
    void aMissingFutureOrClearedDeadlineCannotAuthorize() {
        overdue();
        field(campaign, "proofReviewDeadline", NOW.plusMillis(1));
        assertThat(service.authorizeOverdue(42L)).isFalse();
        field(campaign, "proofReviewDeadline", null);
        assertThat(service.authorizeOverdue(42L)).isFalse();
        assertThat(campaign.isReleaseAuthorized()).isFalse();
        verifyNoInteractions(writer);
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class, names = {"ACTIVE", "CORRECTIONS_REQUESTED", "DISPUTED", "COMPLETED",
            "CANCELLED", "REMOVED"})
    void onlyACampaignAwaitingProofReviewCanAuthorizeAtTheDeadline(CampaignStatus status) {
        overdue();
        field(campaign, "status", status);

        assertThat(service.authorizeOverdue(42L)).isFalse();
        verifyNoInteractions(writer);
    }

    @ParameterizedTest
    @EnumSource(ProofReviewDecision.class)
    void anyBrandDecisionOnTheCurrentProofPreventsAutomaticAuthorization(ProofReviewDecision decision) {
        overdue();
        saved.add(new ProofReview(5L, decision, decision == ProofReviewDecision.REJECTED ? "No" : null, 9L, NOW));

        assertThat(service.authorizeOverdue(42L)).isFalse();
        verifyNoInteractions(writer);
    }

    @Test
    void aHistoricalRejectionAnOldRoundOrNoAcceptedProofCannotAuthorize() {
        overdue();
        saved.add(new ProofReview(4L, ProofReviewDecision.REJECTED, "Old", 9L, NOW.minusSeconds(60)));
        assertThat(service.authorizeOverdue(42L)).isFalse();
        saved.clear();

        field(campaign, "currentSubmissionRound", (short) 2); // not the open round
        assertThat(service.authorizeOverdue(42L)).isFalse();
        field(campaign, "currentSubmissionRound", (short) 1);

        field(campaign, "currentSubmissionId", null);        // campaign never accepted a proof
        assertThat(service.authorizeOverdue(42L)).isFalse();
        verifyNoInteractions(writer);
    }

    @Test
    void aPriorCorrectionDoesNotBlockAFreshUnansweredExpiredRound() {
        overdue();
        field(campaign, "correctionRoundsUsed", (short) 1);
        field(campaign, "currentSubmissionId", 6L);
        field(campaign, "currentSubmissionRound", (short) 2);
        saved.add(new ProofReview(5L, ProofReviewDecision.CORRECTIONS_REQUESTED, "Fix", 9L, NOW.minusSeconds(60)));

        assertThat(service.authorizeOverdue(42L)).isTrue();
        assertThat(campaign.getReleaseSubmissionId()).isEqualTo(6L);
    }

    @Test
    void whenTimerCReleasesBothSidesAreTold() { // TC-F18.1.4 (day 5)
        overdue();

        assertThat(service.authorizeOverdue(42L)).isTrue();

        var captor = org.mockito.ArgumentCaptor.forClass(com.flavors.entity.Notification.class);
        verify(notifications, times(2)).save(captor.capture());
        assertThat(captor.getAllValues()).extracting(com.flavors.entity.Notification::getUserId)
                .containsExactlyInAnyOrder(9L, 7L); // the brand and the creator
        assertThat(captor.getAllValues()).allSatisfy(n ->
                assertThat(n.getType()).isEqualTo(com.flavors.entity.Notification.PAYMENT_AUTO_RELEASE));
    }

    @Test
    void aCampaignThatIsNoLongerEligibleAtTheDeadlineNotifiesNobody() {
        overdue();
        field(campaign, "status", CampaignStatus.DISPUTED);

        assertThat(service.authorizeOverdue(42L)).isFalse();

        verifyNoInteractions(notifications);
    }    private void round(int round) {
        field(campaign, "correctionRoundsUsed", (short) (round - 1));
        submission = submitted(5, 42, round);
        when(submissions.findById(5L)).thenReturn(Optional.of(submission));
    }

    private static ProofSubmission submitted(long id, long campaignId, int round) {
        ProofSubmission submission = new ProofSubmission(campaignId, round);
        field(submission, "id", id);
        submission.submit(NOW.minusSeconds(30));
        return submission;
    }
    @Test
    void approvalTellsTheCreator() {
        service.review(9, 42, 5, request(ProofReviewDecision.APPROVED, null));

        assertThat(sentToCreator().getType()).isEqualTo(com.flavors.entity.Notification.PROOF_APPROVED);
    }

    @Test
    void correctionsTellTheCreator() {
        service.review(9, 42, 5, request(ProofReviewDecision.CORRECTIONS_REQUESTED, "Fix caption"));

        assertThat(sentToCreator().getType())
                .isEqualTo(com.flavors.entity.Notification.PROOF_CORRECTIONS_REQUESTED);
    }

    @Test
    void rejectionTellsTheCreator() {
        service.review(9, 42, 5, request(ProofReviewDecision.REJECTED, "Wrong dish"));

        assertThat(sentToCreator().getType()).isEqualTo(com.flavors.entity.Notification.PROOF_REJECTED);
    }

    private com.flavors.entity.Notification sentToCreator() {
        var captor = org.mockito.ArgumentCaptor.forClass(com.flavors.entity.Notification.class);
        verify(notifications).save(captor.capture());
        assertThat(captor.getValue().getUserId()).isEqualTo(7L); // the creator of the campaign
        assertThat(captor.getValue().getCampaignId()).isEqualTo(42L);
        return captor.getValue();
    }

    private static ProofReviewRequest request(ProofReviewDecision decision, String reason) {
        return new ProofReviewRequest(decision, reason);
    }

    private static void field(Object object, String name, Object value) {
        ReflectionTestUtils.setField(object, name, value);
    }
}
