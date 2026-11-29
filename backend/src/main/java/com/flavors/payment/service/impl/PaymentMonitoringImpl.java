package com.flavors.payment.service.impl;

import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class PaymentMonitoringImpl implements PaymentMonitoring {

    private final EscrowPaymentRepository escrows;
    private final PaymentTransactionRepository transactions;

    public PaymentMonitoringImpl(
            EscrowPaymentRepository escrows,
            PaymentTransactionRepository transactions) {
        this.escrows = escrows;
        this.transactions = transactions;
    }

    @Override
    public Map<Long, EscrowStatus> statuses() {
        return escrows.findAll()
                .stream()
                .collect(Collectors.toMap(
                        EscrowPayment::getCampaignId,
                        EscrowPayment::getStatus));
    }

    @Override
    public Optional<PaymentDetails> details(long campaignId) {

        return escrows.findByCampaignId(campaignId)
                .map(escrow -> new PaymentDetails(
                        escrow.getStatus(),
                        escrow.getAmountCents(),
                        transactions
                                .findByEscrowIdOrderByIdDesc(escrow.getId())
                                .stream()
                                .map(transaction -> new TransactionView(
                                        transaction.getId(),
                                        transaction.getType().name(),
                                        transaction.getStatus().name(),
                                        transaction.getAmountCents(),
                                        transaction.getCreatedAt()))
                                .toList()));
    }
}