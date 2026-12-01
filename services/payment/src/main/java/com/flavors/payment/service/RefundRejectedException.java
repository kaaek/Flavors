package com.flavors.payment.service;

public class RefundRejectedException extends IllegalStateException {

    public RefundRejectedException(String reason) {
        super(reason);
    }
}