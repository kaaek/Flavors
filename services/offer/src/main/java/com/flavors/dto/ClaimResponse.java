package com.flavors.dto;

import com.flavors.contracts.internal.v1.InternalOffersV1.LiveOffer;

/** Only public offer terms and claim state. The token is returned on submission only. */
public record ClaimResponse(String qrToken, Status status, LiveOffer offer) {
    public enum Status { UNUSED, REDEEMED, UNAVAILABLE }

    @Override
    public String toString() {
        return "ClaimResponse[status=" + status + "]";
    }
}
