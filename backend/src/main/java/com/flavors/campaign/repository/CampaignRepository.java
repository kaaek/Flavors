package com.flavors.campaign.repository;

import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.api.CampaignStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CampaignRepository extends JpaRepository<Campaign, Long> {

    /** E.g. the COMPLETED campaigns a creator can choose to feature. */
    List<Campaign> findByCreatorIdAndStatus(Long creatorId, CampaignStatus status);
/** The creator's received campaigns, excluding private brand drafts, most recently updated first. */
        List<Campaign> findByCreatorIdAndStatusNotOrderByUpdatedAtDescIdDesc(Long creatorId, CampaignStatus status);
    /** The brand's own campaigns, most recently changed first. */
    List<Campaign> findByBrandIdOrderByUpdatedAtDescIdDesc(Long brandId);

    /** Filtering by brand in the query means another brand's campaign is simply not found. */
    Optional<Campaign> findByIdAndBrandId(Long id, Long brandId);

    /**
     * Same, and locks the row until the transaction ends, so two requests sending or editing the same
     * campaign at once run one after the other and only the first one sends (and notifies).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Campaign c where c.id = :id and c.brandId = :brandId")
    Optional<Campaign> findByIdAndBrandIdForUpdate(@Param("id") Long id, @Param("brandId") Long brandId);

    /**
     * The campaign row, locked until the transaction ends (UC-F4.1). Every answer to a request (accept, reject,
     * counter, approve, decline) and the expiry job load it this way, so two of them on the same campaign run one
     * after the other, and the second one sees the first one's result and refuses. Delivery-proof drafts and
     * submissions (EEC-46) take the same lock.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Campaign c where c.id = :id")
    Optional<Campaign> findByIdForUpdate(@Param("id") Long id);

    /** Timer B: the ids of campaigns waiting for payment whose payment deadline has passed, oldest first. */
    @Query("select c.id from Campaign c where c.status = :status and c.paymentDeadline <= :now "
            + "order by c.paymentDeadline")
    List<Long> findOverduePaymentIds(@Param("status") CampaignStatus status, @Param("now") Instant now);

    /** Timer A: the ids of requests in these statuses whose response deadline has passed, oldest first. */
    @Query("select c.id from Campaign c where c.status in :statuses and c.responseDeadline <= :now "
            + "order by c.responseDeadline")
    List<Long> findOverdueResponseIds(@Param("statuses") Collection<CampaignStatus> statuses,
                                      @Param("now") Instant now);

    /**
     * Timer C: campaigns whose accepted proof is still unanswered after its deadline, oldest first. Campaign-local: the
     * accepted submission is {@code current_submission_id} (saga S2), and a release authorization or any review clears the
     * deadline, so only an unanswered proof qualifies. A snapshot only; the service re-checks everything under the lock.
     */
    @Query("""
            select c.id from Campaign c
            where c.status = com.flavors.campaign.api.CampaignStatus.PROOF_SUBMITTED
              and c.proofReviewDeadline <= :now
              and c.releaseAuthorizedAt is null
              and c.currentSubmissionId is not null
              and c.currentSubmissionRound = c.correctionRoundsUsed + 1
              and not exists (select r.id from ProofReview r where r.submissionId = c.currentSubmissionId)
            order by c.proofReviewDeadline asc, c.id asc
            """)
    List<Long> findOverdueProofCampaignIds(@Param("now") Instant now, Pageable pageable);
}
