package com.flavors.contracts.events.v1;

import java.time.Instant;

/** A committed campaign transition. Projection consumers compare campaign versions per campaign. */
public record CampaignStatusChangedV1(long campaignId, long brandId, Long creatorId, String name, String fromStatus,
                                      String toStatus, long campaignVersion, Instant changedAt) {

    public static final String TYPE = "campaign.status-changed";
    public static final int VERSION = 1;
}
