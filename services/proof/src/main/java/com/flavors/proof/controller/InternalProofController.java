package com.flavors.proof.controller;

import com.flavors.contracts.internal.v1.InternalProofV1;
import com.flavors.exception.DeliveryProofNotFoundException;
import com.flavors.proof.api.ProofFacade;
import com.flavors.proof.api.SubmissionRef;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The proof service's internal API for campaign ({@link InternalProofV1}). Reads only. Not reachable through the
 * gateway and guarded by the shared internal key ({@code InternalApiKeyFilter}).
 */
@RestController
@RequestMapping("/internal/proof/campaigns/{campaignId}/submissions")
public class InternalProofController {

    private final ProofFacade proof;

    public InternalProofController(ProofFacade proof) {
        this.proof = proof;
    }

    @GetMapping("/{submissionId}")
    InternalProofV1.Submission submitted(@PathVariable long campaignId, @PathVariable long submissionId) {
        return contractOf(proof.findSubmitted(campaignId, submissionId).orElseThrow(DeliveryProofNotFoundException::new));
    }

    @GetMapping("/latest")
    InternalProofV1.Submission latest(@PathVariable long campaignId) {
        return contractOf(proof.latestSubmitted(campaignId).orElseThrow(DeliveryProofNotFoundException::new));
    }

    private static InternalProofV1.Submission contractOf(SubmissionRef ref) {
        return new InternalProofV1.Submission(ref.id(), ref.campaignId(), ref.round());
    }
}
