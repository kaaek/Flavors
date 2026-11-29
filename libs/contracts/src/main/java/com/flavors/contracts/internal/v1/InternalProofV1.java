package com.flavors.contracts.internal.v1;

/**
 * The proof service's internal API (EEC-95 P2a). Campaign reads proof data through it instead of through the
 * in-process {@code ProofFacade}. It is reachable only inside the cluster or compose network (the gateway does not
 * route {@code /internal/**}) and needs the shared internal key in the {@code X-Flavors-Internal-Key} header.
 *
 * <pre>
 * GET /internal/proof/campaigns/{campaignId}/submissions/{submissionId} -> 200 Submission | 404
 *     the submission, if it belongs to the campaign and has been sent (not a draft)
 * GET /internal/proof/campaigns/{campaignId}/submissions/latest         -> 200 Submission | 404
 *     the newest sent submission of the campaign (the highest round)
 * </pre>
 *
 * Both are reads: they need no transaction and are safe to repeat.
 */
public final class InternalProofV1 {

    public static final String KEY_HEADER = InternalUsersV1.KEY_HEADER;

    private InternalProofV1() {
    }

    /** A sent proof submission, as the campaign's review needs it. */
    public record Submission(long id, long campaignId, int round) {
    }
}
