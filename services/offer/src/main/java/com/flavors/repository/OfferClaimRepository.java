package com.flavors.repository;

import com.flavors.entity.OfferClaim;
import com.flavors.entity.OfferClaim.Status;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface OfferClaimRepository extends JpaRepository<OfferClaim, Long> {
    Optional<OfferClaim> findByQrToken(String qrToken);

    @Query("""
            select o.campaignId from OfferClaim c, Offer o
            where c.offerId = o.id and c.qrToken = :qrToken
            """)
    Optional<Long> findCampaignIdByQrToken(String qrToken);

    Optional<OfferClaim> findByOfferIdAndPhoneHashAndStatus(long offerId, String phoneHash, Status status);

    long countByOfferIdAndPhoneHashAndStatus(long offerId, String phoneHash, Status status);
}
