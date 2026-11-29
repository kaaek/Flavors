package com.flavors.campaign.api;

/** The campaign service did not answer (timeout, connection refused, 5xx). Surfaces as HTTP 503; safe to repeat. */
public class CampaignUnavailableException extends RuntimeException {

    public CampaignUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
