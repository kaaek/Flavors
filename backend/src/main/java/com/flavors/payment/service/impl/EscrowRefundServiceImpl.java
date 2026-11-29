package com.flavors.payment.service.impl;

import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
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
import com.flavors.payment.service.RefundRejectedException;
import com.flavors.payment.service.EscrowRefundService;
import com.flavors.platform.messaging.RetryLaterException;
import com.flavors.platform.outbox.OutboxWriter;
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
    private final OutboxWriter outbox;

    public EscrowRefundServiceImpl(
            EscrowPaymentRepository escrows,
            EscrowReleaseOperationRepository releases,
            PaymentTransactionRepository transactions,
            PaymentProvider provider,
            AuditLogger audit,
            OutboxWriter outbox) {

        this.escrows = escrows;
        this.releases = releases;
        this.transactions = transactions;
        this.provider = provider;
        this.audit = audit;
        this.outbox = outbox;
    }

    @Override
    @Transactional(noRollbackFor = RefundRejectedException.class)
    public void refundEscrow(RefundEscrowV1 command) {

        if (!"REMOVED_BY_ADMIN".equals(command.reason())) {
            throw new RefundRejectedException(
                    "UNSUPPORTED_REFUND_REASON");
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
            throw new RefundRejectedException(
                    "ESCROW_NOT_REFUNDABLE");
        }

        if (releases.findByEscrowId(escrow.getId()).isPresent()) {
            throw new RefundRejectedException(
                    "RELEASE_ALREADY_AUTHORIZED");
        }

        if (command.amountCents() != escrow.getAmountCents()) {
            throw new RefundRejectedException(
                    "AMOUNT_MISMATCH");
        }

        // Interim demo-only refund implementation.
        // No real provider transfer is performed under the row lock.
        if (!(provider instanceof DemoPaymentProvider demo)
                || !DemoPaymentProvider.NAME.equals(
                        escrow.getProvider())) {
            throw new RefundRejectedException(
                    "REFUND_PROVIDER_UNSUPPORTED");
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
                .orElseThrow(() -> new RefundRejectedException(
                        "NO_CONFIRMED_CHARGE"));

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

        Instant now = Instant.now();

        escrow.refundHeldEscrow(now);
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

        outbox.write(
                PaymentEscrowRefundedV1.TYPE,
                PaymentEscrowRefundedV1.VERSION,
                "escrow_payment",
                String.valueOf(escrow.getId()),
                null,
                new PaymentEscrowRefundedV1(
                        command.campaignId(),
                        escrow.getId(),
                        command.amountCents(),
                        command.reason(),
                        now
                ));
    }
}