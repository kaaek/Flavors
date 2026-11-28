package com.flavors.payment.dto;

/** The brand's Pay button: where to send the payer. */
public record PaymentStartResponse(String checkoutUrl) {
}
