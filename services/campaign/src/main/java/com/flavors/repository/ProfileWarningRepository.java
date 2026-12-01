package com.flavors.repository;

import com.flavors.entity.ProfileWarning;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProfileWarningRepository extends JpaRepository<ProfileWarning, Long> {

    /** "The warnings on my profile, newest first" (the index in V2 serves it). */
    List<ProfileWarning> findByUserIdOrderByCreatedAtDescIdDesc(Long userId);

    boolean existsByUserIdAndCampaignId(Long userId, Long campaignId);
}
