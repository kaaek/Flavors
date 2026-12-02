package com.flavors.repository;

import com.flavors.entity.ProfileWarning;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProfileWarningRepository extends JpaRepository<ProfileWarning, Long> {

    /** "The warnings on my profile, newest first" (the index in V2 serves it). */
    List<ProfileWarning> findByUserIdOrderByCreatedAtDescIdDesc(Long userId);

    /**
     * The warnings a creator earned by cancelling a campaign that was sent to them. Warnings of a brand user share the
     * table, so the campaign must name this user as its creator; a brand's id never matches.
     */
    @Query("""
            select w from ProfileWarning w
            where w.userId = :creatorId
              and exists (select 1 from com.flavors.campaign.entity.Campaign c
                          where c.id = w.campaignId and c.creatorId = :creatorId)
            order by w.createdAt desc, w.id desc
            """)
    List<ProfileWarning> findCreatorWarnings(@Param("creatorId") long creatorId);

    boolean existsByUserIdAndCampaignId(Long userId, Long campaignId);
}
