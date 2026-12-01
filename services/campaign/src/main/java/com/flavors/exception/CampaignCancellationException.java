package com.flavors.exception;

/** The campaign cannot be cancelled (or its posting date extended) in its state. The web layer turns it into a 409. */
public class CampaignCancellationException extends RuntimeException {

    public CampaignCancellationException(String message) {
        super(message);
    }
}
