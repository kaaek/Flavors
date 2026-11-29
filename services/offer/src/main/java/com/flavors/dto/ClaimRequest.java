package com.flavors.dto;

public record ClaimRequest(String phone, boolean consentAccepted) {
    @Override
    public String toString() {
        return "ClaimRequest[consentAccepted=" + consentAccepted + "]";
    }
}
