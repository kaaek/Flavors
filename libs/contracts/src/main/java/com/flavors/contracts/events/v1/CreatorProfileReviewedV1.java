package com.flavors.contracts.events.v1;

public record CreatorProfileReviewedV1(long creatorId, Decision decision) {
    public static final String TYPE = "creator.profile-reviewed";
    public static final int VERSION = 1;

    public enum Decision { APPROVED, REJECTED }
}
