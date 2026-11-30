package com.flavors.payment.service.impl;

import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.config.ConditionalOnPaymentExecution;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowRefundOperation;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.provider.PaymentProvider;
import com.flavors.payment.repository.EscrowDisputeSettlementRepository;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowRefundOperationRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.payment.service.EscrowRefundService;
import com.flavors.payment.service.RefundRejectedException;
import com.flavors.platform.messaging.RetryLaterException;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.service.AuditLogger;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnPaymentExecution
public class EscrowRefundServiceImpl implements EscrowRefundService {

    private static final Set<String> REFUND_REASONS = Set.of(
            "REMOVED_BY_ADMIN", "CANCELLED_BEFORE_WORK", "NO_PROOF_BY_DEADLINE");

    private final EscrowPaymentRepository escrows;
    private final EscrowReleaseOperationRepository releases;
    private final EscrowDisputeSettlementRepository settlements;
    private final EscrowRefundOperationRepository refunds;
    private final PaymentTransactionRepository transactions;
    private final PaymentProvider provider;
    private final AuditLogger audit;
    private final OutboxWriter outbox;
    private final Clock clock;

    @Autowired
    public EscrowRefundServiceImpl(EscrowPaymentRepository escrows, EscrowReleaseOperationRepository releases,
                                   EscrowDisputeSettlementRepository settlements, EscrowRefundOperationRepository refunds,
                                   PaymentTransactionRepository transactions, PaymentProvider provider, AuditLogger audit,
                                   OutboxWriter outbox) {
        this(escrows, releases, settlements, refunds, transactions, provider, audit, outbox, Clock.systemUTC());
    }

    EscrowRefundServiceImpl(EscrowPaymentRepository escrows, EscrowReleaseOperationRepository releases,
                           EscrowDisputeSettlementRepository settlements, EscrowRefundOperationRepository refunds,
                           PaymentTransactionRepository transactions, PaymentProvider provider, AuditLogger audit,
                           OutboxWriter outbox, Clock clock) {
        this.escrows = escrows;
        this.releases = releases;
        this.settlements = settlements;
        this.refunds = refunds;
        this.transactions = transactions;
        this.provider = provider;
        this.audit = audit;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Override
    @Transactional(noRollbackFor = RefundRejectedException.class)
    public void refundEscrow(RefundEscrowV1 command) {
        if (command.reason() == null || !REFUND_REASONS.contains(command.reason())) {
            throw new RefundRejectedException("UNSUPPORTED_REFUND_REASON");
        }

        EscrowPayment escrow = escrows.findByCampaignIdForUpdate(command.campaignId())
                .orElseThrow(() -> new RetryLaterException("Waiting for escrow creation."));

        if (escrow.isStale(command.campaignVersion()) || escrow.getStatus() == EscrowStatus.REFUNDED) {
            return;
        }

        if (escrow.getStatus() == EscrowStatus.PENDING) {
            throw new RetryLaterException("Waiting for the escrow hold.");
        }

        // Freezing reserves the balance for the dispute, including before an admin decides it. All operation
        // checks run under the escrow lock shared with the freeze and settlement handlers.
        if (escrow.getStatus() == EscrowStatus.FROZEN
                || settlements.findByEscrowId(escrow.getId()).isPresent()
                || refunds.existsByEscrowIdAndReason(escrow.getId(), EscrowRefundOperation.DISPUTE_REMAINDER)) {
            throw new RefundRejectedException("ESCROW_RESERVED_FOR_DISPUTE");
        }

        if (escrow.getStatus() != EscrowStatus.HELD) {
            throw new RefundRejectedException("ESCROW_NOT_REFUNDABLE");
        }

        if (releases.findByEscrowId(escrow.getId()).isPresent()) {
            throw new RefundRejectedException("RELEASE_ALREADY_AUTHORIZED");
        }

        long amount = escrow.getAmountCents();
        if (command.amountCents() != amount) {
            throw new RefundRejectedException("AMOUNT_MISMATCH");
        }

        // Demo refunds do not perform a network request under the escrow lock.
        if (!(provider instanceof DemoPaymentProvider demo) || !DemoPaymentProvider.NAME.equals(escrow.getProvider())) {
            throw new RefundRejectedException("REFUND_PROVIDER_UNSUPPORTED");
        }

        PaymentTransaction charge = transactions.findByEscrowIdAndTypeAndStatusOrderByIdDesc(escrow.getId(),
                        PaymentTransactionType.CHARGE, PaymentTransactionStatus.SUCCEEDED).stream()
                .filter(transaction -> "ACTIVATED".equals(transaction.getActivationOutcome()))
                .filter(transaction -> transaction.getAmountCents() == amount)
                .findFirst()
                .orElseThrow(() -> new RefundRejectedException("NO_CONFIRMED_CHARGE"));

        String refundReference = demo.refundConfirmedCharge(charge.getProviderRef(), amount, "USD");
        PaymentTransaction refund = new PaymentTransaction(escrow.getId(), PaymentTransactionType.REFUND, amount,
                refundReference, "escrow-refund:" + charge.getId());
        refund.succeed();
        transactions.saveAndFlush(refund);

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        escrow.refundHeldEscrow(now);
        escrow.acceptCampaignVersion(command.campaignVersion());

        audit.record("ESCROW_REFUNDED", "escrow_payment", escrow.getId(), Map.of(
                "campaignId", command.campaignId(), "reason", command.reason(), "amountCents", amount,
                "chargeTransactionId", charge.getId(), "refundTransactionId", refund.getId()));
        outbox.write(PaymentEscrowRefundedV1.TYPE, PaymentEscrowRefundedV1.VERSION, "escrow_payment",
                String.valueOf(escrow.getId()), null,
                new PaymentEscrowRefundedV1(command.campaignId(), escrow.getId(), amount, command.reason(), now));
    }
}
