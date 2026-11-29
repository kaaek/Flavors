package com.flavors.campaign.service;

import com.flavors.campaign.entity.Campaign;
import java.time.Instant;

/**
 * The hook where a cancellation after work started enters the dispute process (FR-F9.3, UC-F8.1, EEC-54).
 *
 * <p>EEC-54 replaces the default bean ({@code NoDisputeProcessYet}) with one that, under the campaign lock the caller
 * already holds, creates the dispute (origin {@code CANCELLATION}), moves the campaign to {@code DISPUTED}, bumps its
 * version and writes {@code FreezeEscrow(CANCELLATION)} (money-flow design, saga S5 trigger B), then returns true. The
 * cancellation service then records the cancellation (stage {@code WORK_STARTED}, outcome {@code DISPUTE_OPENED}) and
 * its audit entry. Until then the default returns false and the cancel request is refused with a 409.
 */
public interface CancellationDisputeGateway {

    /**
     * @param cancelledBy the user who asked to cancel
     * @return true when a dispute was opened; false when the dispute process is not available
     */
    boolean openDisputeForCancellation(Campaign campaign, long cancelledBy, Instant now);
}
