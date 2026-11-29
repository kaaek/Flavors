package com.flavors.exception;

/** Also used for another party's dispute, so ownership is never disclosed. */
public class DisputeNotFoundException extends RuntimeException {

    public DisputeNotFoundException() {
        super("Dispute was not found.");
    }
}
