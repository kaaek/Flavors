package com.flavors.proof.api;

/** A sent proof submission, as the campaign's review needs it. */
public record SubmissionRef(long id, long campaignId, int round) {
}
