package com.flavors.payment.service;

import com.flavors.contracts.commands.v1.RefundEscrowV1;

public interface EscrowRefundService {

    void refundEscrow(RefundEscrowV1 command);
}