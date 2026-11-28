package com.flavors.proof.repository;

import com.flavors.proof.entity.ProofLink;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProofLinkRepository extends JpaRepository<ProofLink, Long> {

    List<ProofLink> findBySubmissionIdOrderById(Long submissionId);
}
