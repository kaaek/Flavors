package com.flavors.proof.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.flavors.contracts.events.v1.ProofSubmissionSubmittedV1;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.proof.dto.ProofDraftRequest;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.proof.entity.ProofFile;
import com.flavors.proof.entity.ProofLink;
import com.flavors.proof.entity.ProofSubmission;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.proof.enums.ProofSubmissionStatus;
import com.flavors.platform.security.Role;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import com.flavors.exception.InvalidDeliveryProofException;
import com.flavors.proof.mapper.DeliveryProofMapper;
import com.flavors.proof.repository.ProofFileRepository;
import com.flavors.proof.repository.ProofLinkRepository;
import com.flavors.proof.repository.ProofSubmissionRepository;
import com.flavors.platform.audit.AuditLogger;
import com.flavors.proof.service.ProofFileStorage;
import com.flavors.proof.service.ProofUpload;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Exercises business rules and storage completion callbacks without starting Docker or a database. */
class DeliveryProofServiceImplTest {

    private static final Instant NOW = Instant.parse("2026-11-07T08:00:00Z");
    private final CampaignFacade campaigns = mock(CampaignFacade.class);
    private final ProofSubmissionRepository submissions = mock(ProofSubmissionRepository.class);
    private final ProofLinkRepository links = mock(ProofLinkRepository.class);
    private final ProofFileRepository files = mock(ProofFileRepository.class);
    private final ProofFileStorage storage = mock(ProofFileStorage.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final DeliveryProofServiceImpl service = new DeliveryProofServiceImpl(campaigns, submissions, links,
            files, storage, new DeliveryProofMapper(), audit, outbox, TransactionOperations.withoutTransaction(),
            Clock.fixed(NOW, ZoneOffset.UTC), Duration.ZERO);
    private ProofSubmission draft;

    @BeforeEach
    void setUp() {
        campaign(CampaignStatus.ACTIVE, false);
        draft = new ProofSubmission(42, 1);
        ReflectionTestUtils.setField(draft, "id", 5L);
        when(submissions.findWithLockByCampaignIdAndStatus(42L, ProofSubmissionStatus.DRAFT))
                .thenReturn(Optional.of(draft));
        when(submissions.findByCampaignIdOrderByRoundAsc(42L)).thenReturn(List.of(draft));
        TransactionSynchronizationManager.initSynchronization();
    }

    /** The campaign as the proof service sees it over HTTP: a plain record, round 1, owned by creator 7 and brand 9. */
    private void campaign(CampaignStatus status, boolean screenshotsRequired) {
        ProofCampaign proofCampaign = new ProofCampaign(42L, null, status, 9L, 7L, 1, null, screenshotsRequired);
        if (proofCampaign.visibleToCreator(7L)) {
            when(campaigns.proofCampaignForCreator(7L, 42L)).thenReturn(proofCampaign);
        } else {
            when(campaigns.proofCampaignForCreator(7L, 42L)).thenThrow(new DeliveryProofNotFoundException());
        }
        when(campaigns.proofCampaignForBrand(9L, 42L)).thenReturn(proofCampaign);
        when(campaigns.proofCampaign(42L)).thenReturn(proofCampaign);
    }

    @AfterEach
    void clearTransactionCallbacks() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    void finalSubmissionStoresTheProofAndWritesTheEventForCampaignInTheSameTransaction() {
        when(links.findBySubmissionIdOrderById(5L)).thenReturn(List.of(new ProofLink(5, "https://example.com/post")));

        service.submit(7, 42, null, List.of());

        assertThat(draft.getStatus()).isEqualTo(ProofSubmissionStatus.SUBMITTED);
        assertThat(draft.getSubmittedAt()).isEqualTo(NOW);
        // Campaign decides and starts Timer C when it accepts; proof only tells it what was sent (saga S2).
        verify(outbox).write(eq(ProofSubmissionSubmittedV1.TYPE), eq(1), eq("proof_submission"), eq("5"), isNull(),
                eq(new ProofSubmissionSubmittedV1(42L, 5L, 1, 7L, NOW)));
    }

    @Test
    void aRefusedSubmissionGoesBackToADraftWithItsEvidenceAndSendingTwiceIsHarmless() {
        draft.submit(NOW);
        when(submissions.findById(5L)).thenReturn(Optional.of(draft));

        service.compensateRefusedSubmission(5L, "The campaign was cancelled.");
        service.compensateRefusedSubmission(5L, "The campaign was cancelled.");

        assertThat(draft.getStatus()).isEqualTo(ProofSubmissionStatus.DRAFT);
        assertThat(draft.getSubmittedAt()).isNull();
        verify(audit, times(1)).record(eq("PROOF_SUBMISSION_REVERTED"), eq("proof_submission"), eq(5L), any());
        verify(files, never()).deleteAll(any());
    }

    @Test
    void screenshotsAreOptionalWhenTheAgreementDoesNotRequireThem() {
        when(links.findBySubmissionIdOrderById(5L)).thenReturn(List.of(new ProofLink(5, "https://example.com/post")));

        assertThat(service.submit(7, 42, null, List.of()).screenshotsRequired()).isFalse();
        assertThat(draft.getStatus()).isEqualTo(ProofSubmissionStatus.SUBMITTED);
    }

    @Test
    void aCampaignThatRequiresScreenshotsRefusesAProofWithoutOne() {
        campaign(CampaignStatus.ACTIVE, true);
        when(links.findBySubmissionIdOrderById(5L)).thenReturn(List.of(new ProofLink(5, "https://example.com/post")));

        assertThatThrownBy(() -> service.submit(7, 42, null, List.of()))
                .isInstanceOf(InvalidDeliveryProofException.class)
                .hasMessageContaining("at least one screenshot");
        assertThat(draft.getStatus()).isEqualTo(ProofSubmissionStatus.DRAFT);
        verifyNoInteractions(outbox);
    }

    @Test
    void aCampaignThatRequiresScreenshotsAcceptsAProofWithOne() {
        campaign(CampaignStatus.ACTIVE, true);
        when(links.findBySubmissionIdOrderById(5L)).thenReturn(List.of(new ProofLink(5, "https://example.com/post")));
        when(files.findBySubmissionIdOrderById(5L)).thenReturn(List.of(existingFile()));

        assertThat(service.submit(7, 42, null, List.of()).screenshotsRequired()).isTrue();
        assertThat(draft.getStatus()).isEqualTo(ProofSubmissionStatus.SUBMITTED);
        verify(outbox).write(eq(ProofSubmissionSubmittedV1.TYPE), eq(1), eq("proof_submission"), eq("5"), isNull(),
                any(ProofSubmissionSubmittedV1.class));
    }

    @Test
    void aDraftThatNamesTheCreatorIsNotFoundForHerLikeAnUnknownCampaign() {
        campaign(CampaignStatus.DRAFT, false);
        when(files.findById(8L)).thenReturn(Optional.of(existingFile()));
        when(submissions.findById(5L)).thenReturn(Optional.of(draft));

        assertThatThrownBy(() -> service.getForCreator(7, 42)).isInstanceOf(DeliveryProofNotFoundException.class);
        assertThatThrownBy(() -> service.saveDraft(7, 42, null, List.of()))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        assertThatThrownBy(() -> service.submit(7, 42, null, List.of()))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        assertThatThrownBy(() -> service.download(7, Role.CREATOR, 8))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        verifyNoInteractions(storage, links, audit, outbox);
        verify(submissions, never()).saveAndFlush(any());
    }

    @Test
    void submittedCampaignCannotBeEditedOrSentAgain() {
        campaign(CampaignStatus.PROOF_SUBMITTED, false);

        assertThatThrownBy(() -> service.saveDraft(7, 42, null, List.of()))
                .isInstanceOf(DeliveryProofConflictException.class);
        assertThatThrownBy(() -> service.submit(7, 42, null, List.of()))
                .isInstanceOf(DeliveryProofConflictException.class);
        verifyNoInteractions(storage, submissions, links, files, audit, outbox);
    }

    @Test
    void aDraftCannotContainMoreThanTenLinks() {
        List<String> eleven = IntStream.rangeClosed(1, 11)
                .mapToObj(i -> "https://example.com/post-" + i)
                .toList();

        assertThatThrownBy(() -> service.saveDraft(7, 42, new ProofDraftRequest(eleven, null), List.of()))
                .isInstanceOf(InvalidDeliveryProofException.class)
                .hasMessageContaining("at most 10 links");
        verify(links, never()).saveAll(any());
        verify(links, never()).deleteAll(any());
    }

    @Test
    void draftScreenshotsAreHiddenEvenFromTheBrandAndAdmin() {
        ProofFile file = existingFile();
        when(files.findById(8L)).thenReturn(Optional.of(file));
        when(submissions.findById(5L)).thenReturn(Optional.of(draft));

        assertThat(service.getForBrand(9, 42).submissions()).isEmpty();
        assertThat(service.getForAdmin(42).submissions()).isEmpty();
        assertThatThrownBy(() -> service.download(9, Role.BRAND, 8))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        assertThatThrownBy(() -> service.download(11, Role.ADMIN, 8))
                .isInstanceOf(DeliveryProofNotFoundException.class);
        verifyNoInteractions(storage);
    }

    @Test
    void rollbackRemovesTheNewUploadButPreservesTheOldDraftObject() {
        String uploaded = replaceDraftImage();

        complete(TransactionSynchronization.STATUS_ROLLED_BACK);

        verify(storage).delete(uploaded);
        verify(storage, never()).delete("proof/old.png");
    }

    @Test
    void commitRemovesTheOldDraftObjectButPreservesTheNewUpload() {
        String uploaded = replaceDraftImage();

        complete(TransactionSynchronization.STATUS_COMMITTED);

        verify(storage).delete("proof/old.png");
        verify(storage, never()).delete(uploaded);
    }

    @Test
    void unknownTransactionOutcomeNeverDeletesPotentiallyCommittedEvidence() {
        replaceDraftImage();

        complete(TransactionSynchronization.STATUS_UNKNOWN);

        verify(storage, never()).delete(anyString());
    }

    private String replaceDraftImage() {
        when(files.findBySubmissionIdOrderById(5L)).thenReturn(List.of(existingFile()));
        byte[] png = TestImages.png(2, 2);
        service.saveDraft(7, 42, new ProofDraftRequest(null, List.of()),
                List.of(new ProofUpload("new.png", "image/png", png)));
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storage).store(key.capture(), any(byte[].class), eq("image/png"));
        // Objects are not deleted before the database outcome is known.
        verify(storage, never()).delete(anyString());
        return key.getValue();
    }

    private static ProofFile existingFile() {
        ProofFile file = new ProofFile(5, "proof/old.png", "image/png", 8);
        ReflectionTestUtils.setField(file, "id", 8L);
        return file;
    }

    private static void complete(int outcome) {
        TransactionSynchronizationManager.getSynchronizations().forEach(callback -> callback.afterCompletion(outcome));
    }
}
