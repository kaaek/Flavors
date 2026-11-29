package com.flavors.proof.service;

import com.flavors.proof.dto.DeliveryProofResponse;
import com.flavors.proof.dto.ProofDraftRequest;
import com.flavors.platform.security.Role;
import java.util.List;

/** Creator delivery proof (EEC-46, UC-F5.1). */
public interface DeliveryProofService {

    DeliveryProofResponse getForCreator(long creatorId, long campaignId);

    DeliveryProofResponse saveDraft(long creatorId, long campaignId, ProofDraftRequest request,
                                    List<ProofUpload> newFiles);

    DeliveryProofResponse submit(long creatorId, long campaignId, ProofDraftRequest request,
                                 List<ProofUpload> newFiles);

    /** Submitted versions only; a brand never sees the creator's draft. */
    DeliveryProofResponse getForBrand(long brandId, long campaignId);

    /** Submitted versions only; the later dispute/admin UI can reuse this endpoint. */
    DeliveryProofResponse getForAdmin(long campaignId);

    ProofFileContent download(long userId, Role role, long fileId);

    /**
     * Saga S2 compensation: campaign refused a sent submission, so it goes back to DRAFT (evidence kept). Safe to repeat.
     * Called by the consumer of {@code campaign.proof-submission-refused}, inside its inbox transaction.
     */
    void compensateRefusedSubmission(long submissionId, String reason);
}
