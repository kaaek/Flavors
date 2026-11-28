package com.flavors.proof.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.flavors.proof.api.SubmissionRef;
import com.flavors.proof.entity.ProofSubmission;
import com.flavors.proof.enums.ProofSubmissionStatus;
import com.flavors.proof.repository.ProofSubmissionRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ProofFacadeImplTest {

    private final ProofSubmissionRepository submissions = mock(ProofSubmissionRepository.class);
    private final ProofFacadeImpl facade = new ProofFacadeImpl(submissions);

    private ProofSubmission submission(long id, long campaignId, int round, ProofSubmissionStatus status) {
        ProofSubmission submission = mock(ProofSubmission.class);
        when(submission.getId()).thenReturn(id);
        when(submission.getCampaignId()).thenReturn(campaignId);
        when(submission.getRound()).thenReturn(round);
        when(submission.getStatus()).thenReturn(status);
        return submission;
    }

    @Test
    void aSentSubmissionOfTheCampaignIsFound() {
        ProofSubmission sent = submission(5, 42, 2, ProofSubmissionStatus.SUBMITTED);
        when(submissions.findById(5L)).thenReturn(Optional.of(sent));

        assertThat(facade.findSubmitted(42L, 5L)).contains(new SubmissionRef(5, 42, 2));
    }

    @Test
    void aDraftOrAnotherCampaignsSubmissionIsNotFound() {
        ProofSubmission draft = submission(5, 42, 2, ProofSubmissionStatus.DRAFT);
        ProofSubmission other = submission(6, 43, 1, ProofSubmissionStatus.SUBMITTED);
        when(submissions.findById(5L)).thenReturn(Optional.of(draft));
        when(submissions.findById(6L)).thenReturn(Optional.of(other));

        assertThat(facade.findSubmitted(42L, 5L)).isEmpty();
        assertThat(facade.findSubmitted(42L, 6L)).isEmpty();
    }

    @Test
    void theLatestSentSubmissionIsTheHighestRound() {
        ProofSubmission newest = submission(7, 42, 3, ProofSubmissionStatus.SUBMITTED);
        when(submissions.findFirstByCampaignIdAndStatusOrderByRoundDesc(42L, ProofSubmissionStatus.SUBMITTED))
                .thenReturn(Optional.of(newest));

        assertThat(facade.latestSubmitted(42L)).contains(new SubmissionRef(7, 42, 3));
        assertThat(facade.latestSubmitted(99L)).isEmpty();
    }
}
