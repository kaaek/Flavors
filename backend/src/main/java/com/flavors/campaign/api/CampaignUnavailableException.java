package com.flavors.campaign.api;

/**
 * Campaign did not answer a synchronous call (a timeout, a refused connection, a 5xx): the outcome is unknown and the
 * caller must repeat the call later. In the monolith the calls are in-process and never throw it; a payment service that
 * calls campaign over {@code InternalCampaignsV1} does. Payment then leaves its charge unmarked, and the reconciliation
 * sweep asks again.
 */
public class CampaignUnavailableException extends RuntimeException {

    public CampaignUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
