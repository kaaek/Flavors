package com.flavors.repository;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.entity.Offer;
import com.flavors.entity.OfferCampaignStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

public interface OfferCampaignStatusRepository extends Repository<OfferCampaignStatus, Long> {

    interface StorefrontCandidate {
        Offer getOffer();
        OfferCampaignStatus getCampaign();
    }

    @Query("""
            select o as offer, c as campaign from Offer o, OfferCampaignStatus c
            where o.campaignId = c.campaignId and c.creatorId = :creatorId and c.status = :status
            order by o.id desc
            """)
    List<StorefrontCandidate> findPublicCandidates(long creatorId, CampaignStatus status);

    Optional<OfferCampaignStatus> findByCampaignIdAndBrandIdAndStatus(long campaignId, long brandId,
                                                                      CampaignStatus status);

    Optional<OfferCampaignStatus> findById(Long campaignId);

    /** Serializes claim issuance with other claims and the consumer's versioned updates. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from OfferCampaignStatus c where c.campaignId = :campaignId")
    Optional<OfferCampaignStatus> findByIdForUpdate(@Param("campaignId") long campaignId);

    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM creator_profile cp JOIN app_user u ON u.id = cp.user_id
                WHERE cp.user_id = :creatorId AND cp.verification_status = 'APPROVED'
                  AND cp.storefront_slug IS NOT NULL AND u.status = 'ACTIVE'
            )
            """, nativeQuery = true)
    boolean isPublicCreator(@Param("creatorId") long creatorId);

    /** Apply within the inbox transaction. An older or repeated transition cannot overwrite a newer snapshot. */
    @Modifying
    @Query(value = """
            INSERT INTO offer_campaign_status (campaign_id, brand_id, creator_id, status, campaign_version, changed_at)
            VALUES (:campaignId, :brandId, :creatorId, :status, :campaignVersion, :changedAt)
            ON CONFLICT (campaign_id) DO UPDATE SET
                brand_id = EXCLUDED.brand_id, creator_id = EXCLUDED.creator_id, status = EXCLUDED.status,
                campaign_version = EXCLUDED.campaign_version, changed_at = EXCLUDED.changed_at
            WHERE offer_campaign_status.campaign_version < EXCLUDED.campaign_version
            """, nativeQuery = true)
    void apply(long campaignId, long brandId, Long creatorId, String status, long campaignVersion, Instant changedAt);
}
