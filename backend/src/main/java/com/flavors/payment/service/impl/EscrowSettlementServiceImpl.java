package com.flavors.payment.service.impl;

import com.flavors.contracts.commands.v1.SettleDisputeV1;
import com.flavors.contracts.events.v1.PaymentCommandRejectedV1;
import com.flavors.contracts.events.v1.PaymentDisputeSettledV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.contracts.events.v1.PaymentEscrowReleasedV1;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.config.ConditionalOnPaymentExecution;
import com.flavors.payment.entity.EscrowDisputeSettlement;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowRefundOperation;
import com.flavors.payment.entity.EscrowReleaseOperation;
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
import com.flavors.payment.service.EscrowSettlementService;
import com.flavors.platform.messaging.RetryLaterException;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.platform.web.CorrelationContext;
import com.flavors.service.AuditLogger;
import com.flavors.service.StuckOperationAlert;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Saga S8, payment's half. It takes payment's own lock (the escrow row) and never campaign's, and decides nothing from
 * campaign's state: the command says the percent campaign's admin chose, the escrow says whether it can be executed.
 *
 * <p>Lock order is the same as everywhere in payment: escrow, then the operations, then the payment transactions. Both
 * halves finish through {@link #finalizeIfComplete}, which re-reads both under the escrow lock, so a payout and a refund
 * that confirm at the same moment settle the escrow once (design race R17).
 */
@Service
@ConditionalOnPaymentExecution
public class EscrowSettlementServiceImpl implements EscrowSettlementService {

    private static final Logger LOGGER = LoggerFactory.getLogger(EscrowSettlementServiceImpl.class);
    private static final String CURRENCY = "USD";
    private static final Duration RETRY_AFTER = Duration.ofMinutes(5);

    private final EscrowPaymentRepository escrows;
    private final EscrowReleaseOperationRepository releases;
    private final EscrowRefundOperationRepository refunds;
    private final EscrowDisputeSettlementRepository settlements;
    private final PaymentTransactionRepository transactions;
    private final PaymentProvider provider;
    private final AuditLogger audit;
    private final OutboxWriter outbox;
    private final TransactionOperations tx;
    private final Clock clock;

    @Autowired
    public EscrowSettlementServiceImpl(EscrowPaymentRepository escrows, EscrowReleaseOperationRepository releases,
                                       EscrowRefundOperationRepository refunds,
                                       EscrowDisputeSettlementRepository settlements,
                                       PaymentTransactionRepository transactions, PaymentProvider provider,
                                       AuditLogger audit, OutboxWriter outbox, TransactionOperations tx) {
        this(escrows, releases, refunds, settlements, transactions, provider, audit, outbox, tx, Clock.systemUTC());
    }

    EscrowSettlementServiceImpl(EscrowPaymentRepository escrows, EscrowReleaseOperationRepository releases,
                                EscrowRefundOperationRepository refunds, EscrowDisputeSettlementRepository settlements,
                                PaymentTransactionRepository transactions, PaymentProvider provider, AuditLogger audit,
                                OutboxWriter outbox, TransactionOperations tx, Clock clock) {
        this.escrows = escrows;
        this.releases = releases;
        this.refunds = refunds;
        this.settlements = settlements;
        this.transactions = transactions;
        this.provider = provider;
        this.audit = audit;
        this.outbox = outbox;
        this.tx = tx;
        this.clock = clock;
    }

    @Override
    @Transactional
    public void settleDispute(UUID messageId, SettleDisputeV1 command) {
        EscrowPayment escrow = escrows.findByCampaignIdForUpdate(command.campaignId()).orElse(null);
        if (escrow == null) {
            reject(null, messageId, command.campaignId(), "NO_ESCROW");
            return;
        }
        if (escrow.isStale(command.campaignVersion())) {
            // Not newer than what was already applied: a replay, or an older command that arrived late. T14: a Freeze
            // (v2) that comes after the Settle (v3) lands here and is dropped by its own handler the same way.
            LOGGER.info("Dropping stale command {} (settle-dispute): version {} is not newer than {} on escrow {}.",
                    messageId, command.campaignVersion(), escrow.getLastCampaignVersion(), escrow.getId());
            audit.record("PAYMENT_COMMAND_STALE", "escrow_payment", escrow.getId(), Map.of(
                    "commandMessageId", messageId.toString(), "commandType", SettleDisputeV1.TYPE,
                    "campaignVersion", command.campaignVersion(),
                    "lastCampaignVersion", escrow.getLastCampaignVersion()));
            return;
        }
        if (command.creatorSharePercent() < 0 || command.creatorSharePercent() > 100) {
            escrow.acceptCampaignVersion(command.campaignVersion());
            reject(escrow, messageId, command.campaignId(), "INVALID_SHARE_PERCENT");
            return;
        }
        Optional<EscrowDisputeSettlement> existing = settlements.findByEscrowId(escrow.getId());
        if (existing.isPresent()) {
            // The same decision again is harmless; a different one is not (a decision is final, FR-F8.6).
            escrow.acceptCampaignVersion(command.campaignVersion());
            EscrowDisputeSettlement settlement = existing.get();
            if (settlement.getDisputeId() != command.disputeId()
                    || settlement.getCreatorSharePercent() != command.creatorSharePercent()) {
                reject(escrow, messageId, command.campaignId(), "DIFFERENT_SETTLEMENT_EXISTS");
            }
            return;
        }
        if (escrow.getStatus() == EscrowStatus.PENDING) {
            // The hold lags (design R9): not rejected and not lost. The consumer retries this later.
            throw new RetryLaterException("Escrow " + escrow.getId() + " of campaign " + command.campaignId()
                    + " is still PENDING; the settlement is retried after the hold.");
        }
        escrow.acceptCampaignVersion(command.campaignVersion());
        if (escrow.getStatus() != EscrowStatus.FROZEN && escrow.getStatus() != EscrowStatus.HELD) {
            reject(escrow, messageId, command.campaignId(), "ESCROW_NOT_FROZEN:" + escrow.getStatus());
            return;
        }
        if (releases.findByEscrowId(escrow.getId()).isPresent()) {
            // A full release and a dispute share are mutually exclusive (one operation per escrow).
            reject(escrow, messageId, command.campaignId(), "RELEASE_ALREADY_AUTHORIZED");
            return;
        }
        if (refunds.existsByEscrowIdAndReasonNot(escrow.getId(), EscrowRefundOperation.NOT_HELD_RETURN)) {
            reject(escrow, messageId, command.campaignId(), "REFUND_ALREADY_AUTHORIZED");
            return;
        }
        Instant now = now();
        EscrowDisputeSettlement settlement = new EscrowDisputeSettlement(escrow.getId(), command.disputeId(),
                command.creatorSharePercent(), escrow.getAmountCents(), now);
        PaymentTransaction charge = null;
        if (settlement.getRefundedCents() > 0) {
            charge = activatedCharge(escrow);
            if (charge == null) {
                reject(escrow, messageId, command.campaignId(), "NO_CONFIRMED_CHARGE");
                return;
            }
        }
        if (escrow.getStatus() == EscrowStatus.HELD) {
            // The FreezeEscrow of the dispute is still in flight: freeze it here, in the same transaction.
            escrow.freeze(now);
            audit.record("ESCROW_FROZEN", "escrow_payment", escrow.getId(), Map.of("campaignId", command.campaignId(),
                    "reason", "SETTLE_DISPUTE_BEFORE_FREEZE", "previousStatus", "HELD", "status", "FROZEN"));
        }
        settlements.saveAndFlush(settlement);
        if (settlement.getShareCents() > 0) {
            releases.saveAndFlush(EscrowReleaseOperation.forDispute(escrow.getId(), command.disputeId(),
                    settlement.getShareCents(), now));
        }
        if (settlement.getRefundedCents() > 0) {
            refunds.saveAndFlush(EscrowRefundOperation.disputeRemainder(escrow.getId(), charge.getId(),
                    command.disputeId(), settlement.getRefundedCents(), now, CorrelationContext.current()));
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("campaignId", command.campaignId());
        details.put("escrowId", escrow.getId());
        details.put("disputeId", command.disputeId());
        details.put("creatorSharePercent", settlement.getCreatorSharePercent());
        details.put("shareCents", settlement.getShareCents());
        details.put("feeCents", settlement.getFeeCents());
        details.put("creatorNetCents", settlement.getCreatorNetCents());
        details.put("refundedCents", settlement.getRefundedCents());
        audit.record("DISPUTE_SETTLEMENT_AUTHORIZED", "escrow_payment", escrow.getId(), details);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void finalizeIfComplete(EscrowPayment escrow) {
        EscrowDisputeSettlement settlement = settlements.findByEscrowId(escrow.getId()).orElse(null);
        if (settlement == null || settlement.isSettled()) {
            return;
        }
        if (settlement.getShareCents() > 0 && !releases.findByEscrowId(escrow.getId())
                .map(op -> op.getStatus() == com.flavors.payment.api.PayoutStatus.CONFIRMED).orElse(false)) {
            return;
        }
        EscrowRefundOperation refund = settlement.getRefundedCents() == 0 ? null
                : refunds.findByEscrowIdAndReasonAndStatus(escrow.getId(), EscrowRefundOperation.DISPUTE_REMAINDER,
                        EscrowRefundOperation.CONFIRMED).orElse(null);
        if (settlement.getRefundedCents() > 0 && refund == null) {
            return;
        }
        if (escrow.getStatus() != EscrowStatus.FROZEN) {
            LOGGER.error("ALERT: both halves of the settlement of escrow {} are confirmed but it is {}.",
                    escrow.getId(), escrow.getStatus());
            audit.record("DISPUTE_SETTLEMENT_ESCROW_STATE_UNEXPECTED", "escrow_payment", escrow.getId(),
                    Map.of("campaignId", escrow.getCampaignId(), "status", escrow.getStatus().name()));
            return;
        }
        Instant now = now();
        escrow.settle(settlement.getFeeCents(), settlement.getCreatorNetCents(), settlement.getRefundedCents(), now);
        settlement.markSettled(now);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("campaignId", escrow.getCampaignId());
        details.put("disputeId", settlement.getDisputeId());
        details.put("creatorSharePercent", settlement.getCreatorSharePercent());
        details.put("feeCents", settlement.getFeeCents());
        details.put("creatorNetCents", settlement.getCreatorNetCents());
        details.put("refundedCents", settlement.getRefundedCents());
        details.put("status", escrow.getStatus().name());
        audit.record("DISPUTE_SETTLED", "escrow_payment", escrow.getId(), details);
        if (refund == null) {
            publishSettlement(escrow, settlement, now);
        } else {
            withCorrelation(refund.getCorrelationId(), () -> publishSettlement(escrow, settlement, now));
        }
    }

    private void publishSettlement(EscrowPayment escrow, EscrowDisputeSettlement settlement, Instant now) {
        outbox.write(PaymentDisputeSettledV1.TYPE, PaymentDisputeSettledV1.VERSION, "escrow_payment",
                String.valueOf(escrow.getId()), null, new PaymentDisputeSettledV1(escrow.getCampaignId(),
                        settlement.getDisputeId(), settlement.getCreatorSharePercent(), settlement.getShareCents(),
                        settlement.getFeeCents(), settlement.getCreatorNetCents(), settlement.getRefundedCents(), now));
        if (escrow.getStatus() == EscrowStatus.RELEASED) {
            outbox.write(PaymentEscrowReleasedV1.TYPE, PaymentEscrowReleasedV1.VERSION, "escrow_payment",
                    String.valueOf(escrow.getId()), null, new PaymentEscrowReleasedV1(escrow.getCampaignId(),
                            escrow.getId(), settlement.getFeeCents(), settlement.getCreatorNetCents(),
                            settlement.getRefundedCents(), now));
        }
        // No payment.escrow-refunded here: that event's consumers (cancellation, removal) key on their own reasons, and a
        // dispute's refund is reported by payment.dispute-settled, which carries the refunded cents.
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int processPendingRefunds() {
        int done = 0;
        for (long id : refunds.findDueIds(now(), PageRequest.of(0, 100))) {
            try {
                if (processRefund(id)) {
                    done++;
                }
            } catch (RuntimeException e) {
                LOGGER.warn("Refund {} failed ({}); it stays authorized and is retried.", id,
                        e.getClass().getSimpleName());
            }
        }
        return done;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean processRefund(long operationId) {
        Long escrowId = refunds.findEscrowId(operationId).orElse(null);
        return escrowId != null && Boolean.TRUE.equals(tx.execute(s -> executeRefund(escrowId, operationId)));
    }

    private boolean executeRefund(long escrowId, long operationId) {
        EscrowPayment escrow = escrows.findByIdForUpdate(escrowId).orElseThrow();
        EscrowRefundOperation operation = refunds.findByIdForUpdate(operationId).orElseThrow();
        Instant now = now();
        if (operation.isConfirmed() || (operation.getNextAttemptAt() != null && operation.getNextAttemptAt().isAfter(now))) {
            return false;
        }
        if (!(provider instanceof DemoPaymentProvider demo) || !DemoPaymentProvider.NAME.equals(escrow.getProvider())) {
            operation.recordAttemptFailed(EscrowRefundOperation.PROVIDER_UNSUPPORTED, now.plus(RETRY_AFTER), now);
            LOGGER.warn("Refund {} of escrow {} cannot run: provider {} has no refund capability.", operationId,
                    escrowId, escrow.getProvider());
            alertIfStuck(escrow, operation, now);
            return false;
        }

        PaymentTransaction charge = transactions.findById(operation.getChargeTransactionId()).orElseThrow();
        boolean unheldReturn = EscrowRefundOperation.NOT_HELD_RETURN.equals(operation.getReason());
        if (!Objects.equals(charge.getEscrowId(), escrowId) || charge.getType() != PaymentTransactionType.CHARGE
                || charge.getStatus() != PaymentTransactionStatus.SUCCEEDED
                || !(unheldReturn ? "REFUSED" : "ACTIVATED").equals(charge.getActivationOutcome())) {
            operation.recordAttemptFailed("REFUND_CHARGE_UNVERIFIED", now.plus(RETRY_AFTER), now);
            LOGGER.warn("Refund {} has no matching verified charge.", operationId);
            alertIfStuck(escrow, operation, now);
            return false;
        }
        String reference;
        try {
            // Only the local demo simulation can execute here. Its receipt is deterministic from the persisted charge
            // and operation. A rollback after it returns can replay that receipt without a second transfer.
            reference = demo.refundOperation(operation.getOperationKey(), charge.getProviderRef(),
                    charge.getAmountCents(), operation.getAmountCents(), CURRENCY);
        } catch (RuntimeException e) {
            operation.recordAttemptFailed("PROVIDER_REFUND_FAILED", now.plus(RETRY_AFTER), now);
            alertIfStuck(escrow, operation, now);
            return false;
        }

        withCorrelation(operation.getCorrelationId(), () -> recordRefund(escrow, operation, reference, now));
        return true;
    }

    /** EEC-108: after 10 failed attempts, or at once when the provider cannot refund at all. Retries go on. */
    private static void alertIfStuck(EscrowPayment escrow, EscrowRefundOperation operation, Instant now) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("campaignId", escrow.getCampaignId());
        details.put("escrowId", escrow.getId());
        details.put("operationId", operation.getId());
        details.put("reason", operation.getReason());
        details.put("attempts", operation.getAttempts());
        details.put("lastError", operation.getLastErrorCode());
        if (StuckOperationAlert.raiseIfDue("refund", operation.getAttempts(),
                EscrowRefundOperation.PROVIDER_UNSUPPORTED.equals(operation.getLastErrorCode()),
                operation.getStuckAlertedAt(), now, details)) {
            operation.markStuckAlerted(now);
        }
    }

    private static void withCorrelation(String correlationId, Runnable work) {
        String previousCorrelation = CorrelationContext.current();
        CorrelationContext.clear();
        if (correlationId != null) {
            CorrelationContext.set(correlationId);
        }
        try {
            work.run();
        } finally {
            CorrelationContext.clear();
            if (previousCorrelation != null) {
                CorrelationContext.set(previousCorrelation);
            }
        }
    }

    private void recordRefund(EscrowPayment escrow, EscrowRefundOperation operation, String reference, Instant now) {
        PaymentTransaction refund = new PaymentTransaction(escrow.getId(), PaymentTransactionType.REFUND,
                operation.getAmountCents(), reference, operation.getOperationKey());
        refund.succeed();
        transactions.saveAndFlush(refund);
        operation.confirm(reference, refund.getId(), now);
        switch (operation.getReason()) {
            case EscrowRefundOperation.DISPUTE_REMAINDER -> {
                audit.record("DISPUTE_REMAINDER_REFUNDED", "escrow_refund_operation", operation.getId(), Map.of(
                        "campaignId", escrow.getCampaignId(), "escrowId", escrow.getId(), "operationId", operation.getId(),
                        "amountCents", operation.getAmountCents(), "disputeId", operation.getDisputeId(),
                        "refundTransactionId", refund.getId()));
                finalizeIfComplete(escrow);
            }
            case EscrowRefundOperation.NOT_HELD_RETURN -> {
                audit.record("PAYMENT_REFUNDED", "campaign", escrow.getCampaignId(), Map.of(
                        "transactionId", refund.getId(), "chargeTransactionId", operation.getChargeTransactionId(),
                        "operationId", operation.getId(), "amountCents", operation.getAmountCents()));
                closeUnheldEscrow(escrow, now);
            }
            default -> {
                escrow.refundHeldEscrow(now);
                audit.record("ESCROW_REFUNDED", "escrow_payment", escrow.getId(), Map.of(
                        "campaignId", escrow.getCampaignId(), "reason", operation.getReason(),
                        "amountCents", operation.getAmountCents(), "chargeTransactionId", operation.getChargeTransactionId(),
                        "refundTransactionId", refund.getId(), "operationId", operation.getId()));
                outbox.write(PaymentEscrowRefundedV1.TYPE, PaymentEscrowRefundedV1.VERSION, "escrow_payment",
                        String.valueOf(escrow.getId()), null, new PaymentEscrowRefundedV1(escrow.getCampaignId(),
                                escrow.getId(), operation.getAmountCents(), operation.getReason(), now));
            }
        }
    }

    private void closeUnheldEscrow(EscrowPayment escrow, Instant now) {
        if (escrow.getStatus() != EscrowStatus.PENDING || refunds.existsByEscrowIdAndReasonAndStatus(escrow.getId(),
                EscrowRefundOperation.NOT_HELD_RETURN, EscrowRefundOperation.AUTHORIZED)) {
            return;
        }
        // A window closed before activation cannot accept a charge. OTHER_CHARGE_ACTIVATED, on the other hand,
        // can arrive while the winning charge is still on its way to payment and the escrow is still PENDING.
        var charges = transactions.findByEscrowIdAndTypeAndStatusOrderByIdDesc(escrow.getId(),
                PaymentTransactionType.CHARGE, PaymentTransactionStatus.SUCCEEDED);
        boolean windowClosedWithoutActivation = charges.stream().map(PaymentTransaction::getActivationRefusedReason)
                .anyMatch(reason -> "NOT_AWAITING_PAYMENT".equals(reason) || "WINDOW_CLOSED".equals(reason));
        if (windowClosedWithoutActivation) {
            escrow.refundUnheldCharge(now);
        }
    }

    /** The charge that activated the campaign: paid, and campaign said ACTIVATED. Its refund is the only way back. */
    private PaymentTransaction activatedCharge(EscrowPayment escrow) {
        return transactions.findByEscrowIdAndTypeAndStatusOrderByIdDesc(escrow.getId(), PaymentTransactionType.CHARGE,
                        PaymentTransactionStatus.SUCCEEDED).stream()
                .filter(t -> "ACTIVATED".equals(t.getActivationOutcome()))
                .filter(t -> Objects.equals(t.getAmountCents(), escrow.getAmountCents()))
                .findFirst().orElse(null);
    }

    private void reject(EscrowPayment escrow, UUID messageId, long campaignId, String reason) {
        LOGGER.error("ALERT: payment rejects command {} ({}) for campaign {}: {}", messageId, SettleDisputeV1.TYPE,
                campaignId, reason);
        audit.record("PAYMENT_COMMAND_REJECTED", "escrow_payment", escrow == null ? null : escrow.getId(), Map.of(
                "campaignId", campaignId, "commandMessageId", messageId.toString(),
                "commandType", SettleDisputeV1.TYPE, "reason", reason));
        outbox.write(PaymentCommandRejectedV1.TYPE, PaymentCommandRejectedV1.VERSION, "campaign",
                String.valueOf(campaignId), null,
                new PaymentCommandRejectedV1(campaignId, messageId.toString(), SettleDisputeV1.TYPE, reason));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
