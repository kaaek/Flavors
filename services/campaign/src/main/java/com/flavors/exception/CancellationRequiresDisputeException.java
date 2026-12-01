package com.flavors.exception;

/**
 * Work has started, so a cancellation must go through the dispute process (FR-F9.3, UC-F8.1). The dispute process does
 * not exist yet (EEC-54): the request is recorded in the audit log and refused with a 409. When EEC-54 lands, the
 * {@code CancellationDisputeGateway} opens the dispute instead and this exception is no longer thrown.
 */
public class CancellationRequiresDisputeException extends RuntimeException {

    public CancellationRequiresDisputeException(String message) {
        super(message);
    }
}
