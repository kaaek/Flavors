package com.flavors.exception;

/** The identity service could not be reached, or refused a registration call for a reason other than a duplicate email. */
public class IdentityUnavailableException extends RuntimeException {

    public IdentityUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    public IdentityUnavailableException() {
        this("Registration is temporarily unavailable. Please try again in a moment.", null);
    }
}
