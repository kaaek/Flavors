package com.flavors.campaign.repository;

import com.flavors.campaign.entity.Review;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface ReviewRepository extends JpaRepository<Review, Long> {

    boolean existsByCampaignId(Long campaignId);
    Optional<Review> findByCampaignId(Long campaignId);
}
