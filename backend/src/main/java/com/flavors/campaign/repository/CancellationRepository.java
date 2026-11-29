package com.flavors.campaign.repository;

import com.flavors.campaign.entity.Cancellation;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CancellationRepository extends JpaRepository<Cancellation, Long> {

    /** The cancellation of a campaign, if it was cancelled (a campaign is cancelled at most once). */
    Optional<Cancellation> findFirstByCampaignIdOrderByIdDesc(Long campaignId);
}
