package com.flavors.exception;

import org.springframework.http.HttpStatus;

public class ScanRejectedException extends RuntimeException {

    public enum Reason {
        INVALID_TOKEN(HttpStatus.BAD_REQUEST, "Scan or enter a valid diner QR code."),
        INVALID_BILL(HttpStatus.BAD_REQUEST, "Enter a positive bill total in whole USD cents before discount."),
        WRONG_BRANCH(HttpStatus.CONFLICT, "Select a branch that can accept this offer."),
        ALREADY_USED(HttpStatus.CONFLICT, "This QR code has already been redeemed."),
        OFFER_NOT_LIVE(HttpStatus.CONFLICT, "This offer is no longer live."),
        OFFER_EXPIRED(HttpStatus.CONFLICT, "This offer has expired."),
        OUTSIDE_VALID_TIME(HttpStatus.CONFLICT, "This offer cannot be used on this day or at this time."),
        BELOW_MINIMUM(HttpStatus.CONFLICT, "The bill before discount is below the offer minimum."),
        OFFER_FULL(HttpStatus.CONFLICT, "This offer has reached its redemption limit."),
        PERSON_LIMIT_REACHED(HttpStatus.CONFLICT, "The diner has reached the per-person limit for this offer.");

        private final HttpStatus status;
        private final String detail;

        Reason(HttpStatus status, String detail) {
            this.status = status;
            this.detail = detail;
        }

        public HttpStatus status() {
            return status;
        }
    }

    private final Reason reason;

    public ScanRejectedException(Reason reason) {
        super(reason.detail);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
