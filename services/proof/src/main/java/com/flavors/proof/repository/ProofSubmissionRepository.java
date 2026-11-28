package com.flavors.proof.repository;

import com.flavors.proof.entity.ProofSubmission;
import com.flavors.proof.enums.ProofSubmissionStatus;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface ProofSubmissionRepository extends JpaRepository<ProofSubmission, Long> {

    List<ProofSubmission> findByCampaignIdOrderByRoundAsc(Long campaignId);

    Optional<ProofSubmission> findByCampaignIdAndStatus(Long campaignId, ProofSubmissionStatus status);

    /**
     * The campaign's draft, locked for the editing transaction. The monolith serialized edits and the final submit by
     * locking the campaign row; the campaign is another service now, so the draft row is the lock (EEC-95 P2a).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ProofSubmission> findWithLockByCampaignIdAndStatus(Long campaignId, ProofSubmissionStatus status);

    Optional<ProofSubmission> findFirstByCampaignIdAndStatusOrderByRoundDesc(
            Long campaignId, ProofSubmissionStatus status);
}
