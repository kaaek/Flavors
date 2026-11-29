package com.flavors.campaign.api;

/**
 * Campaign's answer to "this charge was paid" (money-flow design S1, step 3). A refusal is permanent: the campaign status
 * only moves forward and the payment deadline never moves, so the same question never gets a different answer.
 *
 * @param reason for REFUSED: {@code NOT_AWAITING_PAYMENT}, {@code WINDOW_CLOSED}, {@code OTHER_CHARGE_ACTIVATED} or
 *               {@code AMOUNT_MISMATCH}; otherwise null
 */
public record ActivationResult(Outcome outcome, String reason, CampaignStatus status, long campaignVersion) {

    public enum Outcome {
        /** The campaign is ACTIVE because of this charge: payment may hold the escrow. */
        ACTIVATED,
        /** A repeat for the charge that already activated it. */
        ALREADY_ACTIVATED,
        /** The money is not wanted: payment records it as received but not held. */
        REFUSED
    }

    public boolean accepted() {
        return outcome != Outcome.REFUSED;
    }
}
