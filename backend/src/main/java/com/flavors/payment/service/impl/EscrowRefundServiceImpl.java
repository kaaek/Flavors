package com.flavors.payment.service.impl;

import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.provider.PaymentProvider;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.payment.service.EscrowRefundService;
import com.flavors.platform.messaging.RetryLaterException;
import com.flavors.service.AuditLogger;

import java.time.Instant;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EscrowRefundServiceImpl
        implements EscrowRefundService {

    private final EscrowPaymentRepository escrows;
    private final EscrowReleaseOperationRepository releases;
    private final PaymentTransactionRepository transactions;
    private final PaymentProvider provider;
    private final AuditLogger audit;

    public EscrowRefundServiceImpl(
            EscrowPaymentRepository escrows,
            EscrowReleaseOperationRepository releases,
            PaymentTransactionRepository transactions,
            PaymentProvider provider,
            AuditLogger audit) {

        this.escrows = escrows;
        this.releases = releases;
        this.transactions = transactions;
        this.provider = provider;
        this.audit = audit;
    }

    @Override
    @Transactional
    public void refundEscrow(RefundEscrowV1 command) {

        if (!"REMOVED_BY_ADMIN".equals(command.reason())) {
            throw new IllegalArgumentException(
                    "Unsupported refund reason.");
        }

        EscrowPayment escrow =
                escrows.findByCampaignIdForUpdate(command.campaignId())
                        .orElseThrow(() -> new RetryLaterException(
                                "Waiting for escrow creation."));

        if (escrow.isStale(command.campaignVersion())
                || escrow.getStatus() == EscrowStatus.REFUNDED) {
            return;
        }

        if (escrow.getStatus() == EscrowStatus.PENDING) {
            throw new RetryLaterException(
                    "Waiting for the escrow hold.");
        }

        if (escrow.getStatus() != EscrowStatus.HELD
                && escrow.getStatus() != EscrowStatus.FROZEN) {
            throw new IllegalStateException(
                    "Escrow cannot be refunded.");
        }

        if (releases.findByEscrowId(escrow.getId()).isPresent()) {
            throw new IllegalStateException(
                    "Escrow release has already been authorized.");
        }

        if (command.amountCents() != escrow.getAmountCents()) {
            throw new IllegalStateException(
                    "Refund amount does not match escrow.");
        }

        if (!(provider instanceof DemoPaymentProvider demo)
                || !DemoPaymentProvider.NAME.equals(
                        escrow.getProvider())) {
            throw new IllegalStateException(
                    "Only demo escrow refunds are supported.");
        }

        PaymentTransaction charge = transactions
                .findByEscrowIdAndTypeAndStatusOrderByIdDesc(
                        escrow.getId(),
                        PaymentTransactionType.CHARGE,
                        PaymentTransactionStatus.SUCCEEDED)
                .stream()
                .filter(transaction ->
                        "ACTIVATED".equals(
                                transaction.getActivationOutcome()))
                .filter(transaction ->
                        transaction.getAmountCents()
                                == escrow.getAmountCents())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "No confirmed charge found."));

        String refundReference = demo.refundConfirmedCharge(
                charge.getProviderRef(),
                escrow.getAmountCents(),
                "USD");

        PaymentTransaction refund = new PaymentTransaction(
                escrow.getId(),
                PaymentTransactionType.REFUND,
                escrow.getAmountCents(),
                refundReference,
                "escrow-refund:" + charge.getId());

        refund.succeed();

        transactions.saveAndFlush(refund);

        escrow.refundHeldEscrow(Instant.now());
        escrow.acceptCampaignVersion(command.campaignVersion());

        audit.record(
                "ESCROW_REFUNDED",
                "escrow_payment",
                escrow.getId(),
                Map.of(
                        "campaignId", command.campaignId(),
                        "reason", command.reason(),
                        "amountCents", command.amountCents(),
                        "chargeTransactionId", charge.getId(),
                        "refundTransactionId", refund.getId()
                ));
    }
}