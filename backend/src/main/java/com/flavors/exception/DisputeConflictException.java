package com.flavors.exception;

/** The dispute is in a state that refuses the request: evidence after the window, a second different decision (409). */
public class DisputeConflictException extends RuntimeException {

    public DisputeConflictException(String message) {
        super(message);
    }
}
