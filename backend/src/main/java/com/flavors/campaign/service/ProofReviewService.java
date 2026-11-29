package com.flavors.campaign.service;

import com.flavors.campaign.dto.CampaignProofReviewsResponse;
import com.flavors.campaign.dto.ProofReviewRequest;
import com.flavors.campaign.dto.ProofReviewResponse;
import com.flavors.enums.Role;
import java.util.List;

/** Brand review core (EEC-47); settlement and dispute creation remain separate stories. */
public interface ProofReviewService {

    ProofReviewResponse review(long brandId, long campaignId, long submissionId, ProofReviewRequest request);

    CampaignProofReviewsResponse history(long userId, Role role, long campaignId);

    /** Bounded candidates for Timer C (a campaign-local snapshot); this method decides and moves nothing. */
    List<Long> findOverdueCampaignIds();

    /**
     * Timer C for one campaign: re-checks every rule under the campaign lock, in its own transaction, and authorizes the
     * release (saga S3, trigger B). Payment is commanded to execute it; nothing moves here.
     *
     * @return false, changing nothing, if the campaign is no longer eligible
     */
    boolean authorizeOverdue(long campaignId);
}
