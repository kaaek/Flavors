package com.flavors.campaign.repository;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.CreatorPaymentCampaign;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Campaign.MoneyOutcome;
import com.flavors.campaign.enums.CancellationOutcome;
import com.flavors.campaign.enums.DisputeStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CampaignRepository extends JpaRepository<Campaign, Long> {

    String PAYMENT_CONTEXT = """
            from Campaign c
            left join Dispute d on d.campaignId = c.id
            left join Cancellation ca on ca.campaignId = c.id
                and ca.id = (select max(existing.id) from Cancellation existing where existing.campaignId = c.id)
            """;

    @Query("""
            select c.id from Campaign c
            where c.status = com.flavors.campaign.api.CampaignStatus.AWAITING_PAYMENT
              and (:beforeId is null or c.id < :beforeId)
            order by c.id desc
            """)
    List<Long> findAwaitingPaymentIds(@Param("beforeId") Long beforeId, Pageable limit);

    @Query("""
            select c.id as id, c.status as status, c.moneyOutcome as moneyOutcome
            from Campaign c
            where c.id > :afterId and (c.status = 'EXPIRED' or c.moneyOutcome is not null)
            order by c.id
            """)
    List<EscrowConsistencyFacts> findEscrowConsistencyFacts(@Param("afterId") long afterId, Pageable limit);

    interface EscrowConsistencyFacts {
        long getId();
        CampaignStatus getStatus();
        MoneyOutcome getMoneyOutcome();
    }

    @Query("""
            select c.id as id, c.name as name, c.status as status, c.moneyOutcome as moneyOutcome,
                   c.brandId as brandId, c.creatorId as creatorId, c.agreedPriceCents as agreedPriceCents,
                   d.status as disputeStatus, ca.outcome as cancellationOutcome
            """ + PAYMENT_CONTEXT + " where c.id in :ids")
    List<PaymentFacts> findPaymentMonitoringFacts(@Param("ids") Collection<Long> ids);

    interface PaymentFacts {
        Long getId();
        String getName();
        CampaignStatus getStatus();
        MoneyOutcome getMoneyOutcome();
        Long getBrandId();
        Long getCreatorId();
        Long getAgreedPriceCents();
        DisputeStatus getDisputeStatus();
        CancellationOutcome getCancellationOutcome();
    }

    String CREATOR_PAYMENT_SCOPE = " where c.creatorId = :creatorId and c.status <> 'DRAFT'";

    String CREATOR_PAYMENT_CONTEXT = """
            select new com.flavors.campaign.api.CreatorPaymentCampaign(
                c.id, c.name, coalesce(b.businessName, 'A brand'), c.status, c.agreedPriceCents,
                case when ca.outcome = 'FULL_REFUND' then true else false end,
                case when d.status = 'DECIDED' then true else false end)
            """ + PAYMENT_CONTEXT + " left join Brand b on b.userId = c.brandId" + CREATOR_PAYMENT_SCOPE;

    @Query(value = CREATOR_PAYMENT_CONTEXT + " order by c.id desc",
            countQuery = "select count(c) from Campaign c" + CREATOR_PAYMENT_SCOPE)
    Page<CreatorPaymentCampaign> findCreatorPaymentCampaigns(@Param("creatorId") long creatorId, Pageable pageable);

    @Query(CREATOR_PAYMENT_CONTEXT + " and c.id = :campaignId")
    Optional<CreatorPaymentCampaign> findCreatorPaymentCampaign(@Param("creatorId") long creatorId,
                                                                 @Param("campaignId") long campaignId);

    /**
     * EEC-51: the brand's campaigns for its results page, drafts left out, with what decides whether one is over (the
     * money outcome, the dispute and the latest cancellation, the same joins as EEC-53 and EEC-58) and the creator's
     * name. Filtering by brand in the query means another brand's campaign is simply not found.
     */
    String BRAND_ANALYTICS_CONTEXT = """
            select c.id as id, c.name as name, c.status as status, c.creatorId as creatorId,
                   cp.displayName as creatorName, c.agreedPriceCents as agreedPriceCents, c.updatedAt as updatedAt,
                   c.moneyOutcome as moneyOutcome, d.status as disputeStatus, ca.outcome as cancellationOutcome
            """ + PAYMENT_CONTEXT + " left join CreatorProfile cp on cp.userId = c.creatorId"
            + " where c.brandId = :brandId and c.status <> 'DRAFT'";

    @Query(BRAND_ANALYTICS_CONTEXT + " order by c.updatedAt desc, c.id desc")
    List<BrandAnalyticsFacts> findBrandAnalyticsCampaigns(@Param("brandId") long brandId);

    @Query(BRAND_ANALYTICS_CONTEXT + " and c.id = :campaignId")
    Optional<BrandAnalyticsFacts> findBrandAnalyticsCampaign(@Param("brandId") long brandId,
                                                             @Param("campaignId") long campaignId);

    interface BrandAnalyticsFacts {
        Long getId();
        String getName();
        CampaignStatus getStatus();
        Long getCreatorId();
        String getCreatorName();
        Long getAgreedPriceCents();
        Instant getUpdatedAt();
        MoneyOutcome getMoneyOutcome();
        DisputeStatus getDisputeStatus();
        CancellationOutcome getCancellationOutcome();
    }

    /** The creator's received campaigns, excluding private brand drafts, most recently updated first. */
    List<Campaign> findByCreatorIdAndStatusNotOrderByUpdatedAtDescIdDesc(Long creatorId, CampaignStatus status);

    Optional<Campaign> findByIdAndCreatorIdAndStatusNot(Long id, Long creatorId, CampaignStatus status);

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

    /** Timer A: the ids of requests whose current phase deadline has passed. */
    @Query("""
            select c.id from Campaign c where c.status in :statuses and (
                (c.status = com.flavors.campaign.api.CampaignStatus.AWAITING_CREATOR_RESPONSE
                    and c.responseDeadline <= :now) or
                (c.status = com.flavors.campaign.api.CampaignStatus.COUNTERED
                    and c.brandResponseDeadline <= :now) or
                (c.status = com.flavors.campaign.api.CampaignStatus.AWAITING_CREATOR_RECONFIRMATION
                    and c.reconfirmationDeadline <= :now)
            )
            """)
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
