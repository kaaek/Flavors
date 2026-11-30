package com.flavors.contracts.internal.v1;

import java.time.Instant;

/** Read-only creator data for campaign composition. */
public final class InternalCreatorsV1 {

    public static final String KEY_HEADER = InternalUsersV1.KEY_HEADER;
    public static final String ENGAGEMENT_PATH = "/internal/creators/v1/{creatorId}/campaigns/{campaignId}/engagement";
    public static final String ENGAGEMENT_FRESHNESS_PATH =
            "/internal/creators/v1/{creatorId}/campaigns/{campaignId}/engagement-freshness";

    private InternalCreatorsV1() {
    }

    public record Engagement(long views, long likes, long comments, long shares) {
    }

    /**
     * How fresh the campaign's engagement figures are (EX-F13.1.3): when its posts were last pulled (null while no post
     * is linked to it), and whether the creator's accounts behind them are still connected.
     */
    public record EngagementFreshness(Instant lastUpdatedAt, boolean accountConnected) {
    }
}
