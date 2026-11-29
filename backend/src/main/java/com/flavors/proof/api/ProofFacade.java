package com.flavors.proof.api;

import java.util.Optional;

/**
 * What the other packages (campaign) may ask of the proof side: which submissions exist, never the entities or the
 * stored evidence. Everything else in {@code com.flavors.proof} is internal.
 *
 * <p>Since EEC-95 P2a the proof side is its own service ({@code services/proof}); this interface is campaign's view of
 * it, implemented by {@code RestProofFacade} over the proof service's internal API ({@code InternalProofV1}). Both
 * calls are reads, so they need no shared transaction.
 */
public interface ProofFacade {

    /** The submission, if it belongs to this campaign and has been sent (not a draft). */
    Optional<SubmissionRef> findSubmitted(long campaignId, long submissionId);

    /** The newest sent submission of the campaign (the highest round), if any. */
    Optional<SubmissionRef> latestSubmitted(long campaignId);
}
