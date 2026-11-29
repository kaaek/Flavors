package com.flavors.repository;

import com.flavors.entity.OfferClaim;
import com.flavors.entity.OfferClaim.Status;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OfferClaimRepository extends JpaRepository<OfferClaim, Long> {
    Optional<OfferClaim> findByQrToken(String qrToken);

    Optional<OfferClaim> findByOfferIdAndPhoneHashAndStatus(long offerId, String phoneHash, Status status);

    long countByOfferIdAndPhoneHashAndStatus(long offerId, String phoneHash, Status status);
}
