package com.flavors.contracts.internal.v1;

import java.time.Instant;

/**
 * The campaign's internal API for the proof service (EEC-95 P2a). Same protection as {@link InternalUsersV1}: never
 * routed by the gateway, guarded by the shared {@code X-Flavors-Internal-Key}.
 *
 * <pre>
 * GET  /internal/campaigns/{id}/proof-context   -> 200 ProofContext | 404
 *      what the proof service needs to know about a campaign: owner, status, open proof round (a plain read)
 * POST /internal/campaigns/{id}/proof-submitted  ProofSubmitted -> 200 ProofContext | 404 | 409 problem
 *      "The creator sent the final proof for this round." Campaign takes its row lock, re-checks that it still accepts
 *      proof (ACTIVE or CORRECTIONS_REQUESTED, and the round is the open one), and only then moves to PROOF_SUBMITTED
 *      and starts Timer C. Idempotent: a repeat for a round the campaign already accepted answers 200 and changes
 *      nothing (key = campaignId + round, also sent as the {@code Idempotency-Key} header {@code <campaignId>:<round>}).
 *      409 means the campaign moved on (cancelled, expired, another round, ...): the proof service must put its
 *      submission back to a draft.
 * </pre>
 *
 * INTERIM (EEC-95 P2a): this call is a partial saga, replaced by the outbox event {@code proof.submission-submitted}
 * (saga design S2) in P2b.
 */
public final class InternalCampaignsV1 {

    public static final String KEY_HEADER = InternalUsersV1.KEY_HEADER;
    public static final String IDEMPOTENCY_HEADER = "Idempotency-Key";

    private InternalCampaignsV1() {
    }

    /** The idempotency key of a proof-submitted call. */
    public static String proofSubmittedKey(long campaignId, int round) {
        return campaignId + ":" + round;
    }

    /** @param status a {@code CampaignStatus} name, for example {@code ACTIVE} */
    public record ProofContext(long id, String name, String status, Long brandId, Long creatorId,
                               int currentProofRound, Instant proofReviewDeadline, boolean screenshotsRequired) {
    }

    /** @param round the proof round being submitted; reviewDeadline is Timer C's due time */
    public record ProofSubmitted(int round, Instant submittedAt, Instant reviewDeadline) {
    }
}
