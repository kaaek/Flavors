package com.flavors.contracts.events.v1;

import java.time.Instant;

/**
 * Campaign (saga S1): the campaign became ACTIVE because this charge was paid in time. Payment uses it to repair a
 * hold that was lost after campaign had already decided (it re-runs the hold for that charge).
 */
public record CampaignActivatedV1(long campaignId, long chargeTransactionId, Instant activatedAt,
                                  long campaignVersion) {

    public static final String TYPE = "campaign.activated";
    public static final int VERSION = 1;
}
