package com.flavors.campaign.service;

/**
 * Timer B (FR-F7.6): the campaign side of the payment deadline. The campaign decides that the window is over; payment
 * only closes its unfinished attempts ({@link com.flavors.payment.api.PaymentFacade#closePaymentWindow}).
 */
public interface PaymentWindowService {

    /** Expires campaigns whose payment deadline has passed and nothing is held. */
    int expireOverduePayments();
}
