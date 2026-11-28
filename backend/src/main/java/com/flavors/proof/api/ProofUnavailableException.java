package com.flavors.proof.api;

/** The proof service could not answer. Surfaces to the caller as HTTP 503; the call is safe to repeat. */
public class ProofUnavailableException extends RuntimeException {

    public ProofUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
