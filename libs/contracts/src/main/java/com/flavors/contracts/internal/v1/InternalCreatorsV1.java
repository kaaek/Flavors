package com.flavors.contracts.internal.v1;

/** Read-only creator data for campaign composition. */
public final class InternalCreatorsV1 {

    public static final String KEY_HEADER = InternalUsersV1.KEY_HEADER;
    public static final String ENGAGEMENT_PATH = "/internal/creators/v1/{creatorId}/campaigns/{campaignId}/engagement";

    private InternalCreatorsV1() {
    }

    public record Engagement(long views, long likes, long comments, long shares) {
    }
}
