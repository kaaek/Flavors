package com.flavors.payment.repository;

import com.flavors.payment.entity.EscrowDisputeSettlement;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EscrowDisputeSettlementRepository extends JpaRepository<EscrowDisputeSettlement, Long> {

    Optional<EscrowDisputeSettlement> findByEscrowId(Long escrowId);
}
