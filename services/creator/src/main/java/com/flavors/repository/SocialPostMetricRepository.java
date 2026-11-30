package com.flavors.repository;

import com.flavors.entity.SocialPostMetric;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface SocialPostMetricRepository extends JpaRepository<SocialPostMetric, Long> {

    interface CampaignEngagement {
        long getViews();
        long getLikes();
        long getComments();
        long getShares();
    }

    @Query("""
            select coalesce(sum(p.views), 0) as views, coalesce(sum(p.likes), 0) as likes,
                   coalesce(sum(p.comments), 0) as comments, coalesce(sum(p.shares), 0) as shares
            from SocialPostMetric p join SocialAccount a on a.id = p.socialAccountId
            where p.campaignId = :campaignId and a.creatorId = :creatorId
            """)
    CampaignEngagement engagement(long creatorId, long campaignId);

    /** When the campaign's posts were last pulled; empty while no post of the creator is linked to it (EEC-51). */
    @Query("""
            select max(p.pulledAt)
            from SocialPostMetric p join SocialAccount a on a.id = p.socialAccountId
            where p.campaignId = :campaignId and a.creatorId = :creatorId
            """)
    Optional<Instant> lastPulledAt(long creatorId, long campaignId);

    /** How many of the creator's accounts behind the campaign's posts are not connected any more (EX-F13.1.3). */
    @Query("""
            select count(distinct a.id)
            from SocialPostMetric p join SocialAccount a on a.id = p.socialAccountId
            where p.campaignId = :campaignId and a.creatorId = :creatorId
              and a.status <> com.flavors.enums.SocialAccountStatus.CONNECTED
            """)
    long countDisconnectedAccounts(long creatorId, long campaignId);

    /** The stored figures of one post, so a new pull overwrites them instead of adding a row. */
    Optional<SocialPostMetric> findBySocialAccountIdAndExternalPostId(Long socialAccountId, String externalPostId);

    List<SocialPostMetric> findBySocialAccountId(Long socialAccountId);

    /** True if any post of this account was made for a campaign, so its figures feed that campaign's results. */
    boolean existsBySocialAccountIdAndCampaignIdIsNotNull(Long socialAccountId);

    /** Used when the creator removes the account: its pulled figures go with it. */
    void deleteBySocialAccountId(Long socialAccountId);
}
