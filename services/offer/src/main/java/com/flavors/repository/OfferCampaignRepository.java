package com.flavors.repository;

import com.flavors.entity.Offer;
import com.flavors.entity.OfferCampaign;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

public interface OfferCampaignRepository extends Repository<OfferCampaign, Long> {

    interface StorefrontCandidate {
        Offer getOffer();
        OfferCampaign getCampaign();
    }

    /** The service applies the same offer state rule here and on the brand's offer page. */
    @Query("""
            select o as offer, c as campaign from Offer o, OfferCampaign c
            where o.campaignId = c.id and c.creatorId = :creatorId
            order by o.id desc
            """)
    List<StorefrontCandidate> findPublicCandidates(@Param("creatorId") long creatorId);

    Optional<OfferCampaign> findByIdAndBrandId(Long id, Long brandId);

    /** The campaign and the offer use the same row lock to serialize activation with an offer save. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from OfferCampaign c where c.id = :id and c.brandId = :brandId")
    Optional<OfferCampaign> findByIdAndBrandIdForUpdate(@Param("id") Long id, @Param("brandId") Long brandId);
}
