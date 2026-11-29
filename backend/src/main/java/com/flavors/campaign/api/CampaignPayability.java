package com.flavors.campaign.api;

import java.time.Instant;

/**
 * "May this brand pay for this campaign now?", a plain read with no lock (money-flow design S1, step 1). It can be stale by
 * the time the charge is paid, which is harmless: activation is where campaign decides.
 *
 * @param payable          true only in AWAITING_PAYMENT inside the payment window
 * @param agreedPriceCents what the escrow must hold
 */
public record CampaignPayability(boolean payable, CampaignStatus status, Long agreedPriceCents, Instant paymentDeadline,
                                 long brandId, Long creatorId, String name, long campaignVersion) {
}
