package com.flavors.proof;

import com.flavors.proof.api.ProofFacade;
import com.flavors.proof.api.SubmissionRef;
import com.flavors.proof.entity.ProofSubmission;
import com.flavors.proof.enums.ProofSubmissionStatus;
import com.flavors.proof.repository.ProofSubmissionRepository;
import java.util.Optional;

/**
 * Test stand-in for the proof service (EEC-95 P2a): answers the facade from the {@code proof_submission} rows of the
 * shared test database, the way the proof service's internal API does (same rules as its {@code ProofFacadeImpl}).
 * Campaign and payment tests seed {@code proof_submission} rows directly, so this keeps them independent of a running
 * proof service. The real HTTP client has its own test ({@code RestProofFacadeTest}).
 */
public class DbProofFacade implements ProofFacade {

    private final ProofSubmissionRepository submissions;

    public DbProofFacade(ProofSubmissionRepository submissions) {
        this.submissions = submissions;
    }

    @Override
    public Optional<SubmissionRef> findSubmitted(long campaignId, long submissionId) {
        return submissions.findById(submissionId)
                .filter(found -> found.getCampaignId().equals(campaignId)
                        && found.getStatus() == ProofSubmissionStatus.SUBMITTED)
                .map(DbProofFacade::refOf);
    }

    @Override
    public Optional<SubmissionRef> latestSubmitted(long campaignId) {
        return submissions.findFirstByCampaignIdAndStatusOrderByRoundDesc(campaignId, ProofSubmissionStatus.SUBMITTED)
                .map(DbProofFacade::refOf);
    }

    private static SubmissionRef refOf(ProofSubmission submission) {
        return new SubmissionRef(submission.getId(), submission.getCampaignId(), submission.getRound());
    }
}
