package com.flavors.proof.service.impl;

import com.flavors.proof.api.ProofFacade;
import com.flavors.proof.api.SubmissionRef;
import com.flavors.proof.entity.ProofSubmission;
import com.flavors.proof.enums.ProofSubmissionStatus;
import com.flavors.proof.repository.ProofSubmissionRepository;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * The proof side's published interface, served to campaign over HTTP by {@code InternalProofController} (EEC-95 P2a).
 * Reads only.
 */
@Service
public class ProofFacadeImpl implements ProofFacade {

    private final ProofSubmissionRepository submissions;

    public ProofFacadeImpl(ProofSubmissionRepository submissions) {
        this.submissions = submissions;
    }

    @Override
    public Optional<SubmissionRef> findSubmitted(long campaignId, long submissionId) {
        return submissions.findById(submissionId)
                .filter(found -> found.getCampaignId().equals(campaignId)
                        && found.getStatus() == ProofSubmissionStatus.SUBMITTED)
                .map(ProofFacadeImpl::refOf);
    }

    @Override
    public Optional<SubmissionRef> latestSubmitted(long campaignId) {
        return submissions.findFirstByCampaignIdAndStatusOrderByRoundDesc(campaignId, ProofSubmissionStatus.SUBMITTED)
                .map(ProofFacadeImpl::refOf);
    }

    private static SubmissionRef refOf(ProofSubmission submission) {
        return new SubmissionRef(submission.getId(), submission.getCampaignId(), submission.getRound());
    }
}
