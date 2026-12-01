package com.flavors.repository;

import com.flavors.entity.OfferCampaign;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

public interface OfferCampaignRepository extends Repository<OfferCampaign, Long> {

    Optional<OfferCampaign> findByIdAndBrandId(Long id, Long brandId);

    Optional<OfferCampaign> findByIdAndCreatorId(Long id, Long creatorId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from OfferCampaign c where c.id = :id and c.creatorId = :creatorId")
    Optional<OfferCampaign> findByIdAndCreatorIdForUpdate(@Param("id") Long id, @Param("creatorId") Long creatorId);

    /** The campaign and the offer use the same row lock to serialize activation with an offer save. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from OfferCampaign c where c.id = :id and c.brandId = :brandId")
    Optional<OfferCampaign> findByIdAndBrandIdForUpdate(@Param("id") Long id, @Param("brandId") Long brandId);
}
