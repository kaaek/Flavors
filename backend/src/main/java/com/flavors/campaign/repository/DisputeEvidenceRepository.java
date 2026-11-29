package com.flavors.campaign.repository;

import com.flavors.campaign.entity.DisputeEvidence;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DisputeEvidenceRepository extends JpaRepository<DisputeEvidence, Long> {

    List<DisputeEvidence> findByDisputeIdOrderByCreatedAtAscIdAsc(Long disputeId);

    long countByDisputeId(Long disputeId);
}
