package com.flavors.campaign.repository;

import com.flavors.campaign.entity.Dispute;
import com.flavors.campaign.enums.DisputeStatus;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DisputeRepository extends JpaRepository<Dispute, Long> {

    /** A campaign has at most one dispute (campaign_id is unique, V5). */
    Optional<Dispute> findByCampaignId(Long campaignId);

    /**
     * Scalar lookups for the lock order below: the caller needs the campaign's id (or the dispute's) before it can lock the
     * campaign, and must not load the dispute entity first, because a locked read in the same persistence context would
     * hand back that stale copy and a decision made meanwhile would go unseen.
     */
    @Query("select d.campaignId from Dispute d where d.id = :id")
    Optional<Long> findCampaignIdById(@Param("id") Long id);

    @Query("select d.id from Dispute d where d.campaignId = :campaignId")
    Optional<Long> findIdByCampaignId(@Param("campaignId") Long campaignId);

    /**
     * The dispute row, locked. Always taken after the campaign's row lock (campaign first, then the dispute), the order of
     * the design's saga S8, so two admins deciding at once take turns and the second sees the first's decision.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from Dispute d where d.id = :id")
    Optional<Dispute> findByIdForUpdate(@Param("id") Long id);

    /** The admin's list (FR-F8.4): open disputes, the oldest first (the one closest to its seven days). */
    List<Dispute> findByStatusOrderByOpenedAtAscIdAsc(DisputeStatus status);
}
