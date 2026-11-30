package com.flavors.payment.repository;

import com.flavors.payment.entity.EscrowDisputeSettlement;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowRefundOperation;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.enums.PaymentTransactionStatus;

/** Payment-local read from one database snapshot. Only the public mapper may turn this into a response. */
public record EscrowReadSnapshot(EscrowPayment escrow, EscrowReleaseOperation release, EscrowRefundOperation refund,
                                 EscrowDisputeSettlement settlement, PaymentTransactionStatus chargeStatus) {}
