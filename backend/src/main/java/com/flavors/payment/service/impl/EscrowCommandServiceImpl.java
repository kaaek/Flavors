package com.flavors.payment.service.impl;

import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.contracts.commands.v1.ClosePaymentWindowV1;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.PaymentCommandRejectedV1;
import com.flavors.contracts.events.v1.PaymentEscrowFrozenV1;
import com.flavors.contracts.events.v1.PaymentReleaseAuthorizedV1;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.config.ConditionalOnPaymentExecution;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowRefundOperation;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.payment.enums.ReleaseAuthorizationSource;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowRefundOperationRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.payment.service.EscrowCommandService;
import com.flavors.payment.service.EscrowRefundService;
import com.flavors.payment.service.RefundRejectedException;
import com.flavors.platform.messaging.RetryLaterException;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.service.AuditLogger;
import java.time.Clock;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The escrow side of the money commands. It takes payment's own lock (the escrow row), never campaign's, and decides
 * nothing from campaign state: the command says what campaign decided, the escrow says whether it can be executed.
 */
@Service
@ConditionalOnPaymentExecution
public class EscrowCommandServiceImpl implements EscrowCommandService {

    private static final Logger LOGGER = LoggerFactory.getLogger(EscrowCommandServiceImpl.class);

    private final EscrowPaymentRepository escrows;
    private final EscrowReleaseOperationRepository operations;
    private final EscrowRefundOperationRepository refundOperations;
    private final PaymentTransactionRepository transactions;
    private final AuditLogger audit;
    private final OutboxWriter outbox;
    private final EscrowRefundService refunds;
    private final Clock clock;

    @Autowired
    public EscrowCommandServiceImpl(EscrowPaymentRepository escrows, EscrowReleaseOperationRepository operations,
                                    PaymentTransactionRepository transactions, AuditLogger audit, OutboxWriter outbox,
                                    EscrowRefundService refunds, EscrowRefundOperationRepository refundOperations) {
        this(escrows, operations, transactions, audit, outbox, refunds, refundOperations, Clock.systemUTC());
    }

    EscrowCommandServiceImpl(EscrowPaymentRepository escrows, EscrowReleaseOperationRepository operations,
                             PaymentTransactionRepository transactions, AuditLogger audit, OutboxWriter outbox,
                             EscrowRefundService refunds, EscrowRefundOperationRepository refundOperations, Clock clock) {
        this.escrows = escrows;
        this.operations = operations;
        this.transactions = transactions;
        this.audit = audit;
        this.outbox = outbox;
        this.refunds = refunds;
        this.refundOperations = refundOperations;
        this.clock = clock;
    }

    @Override
    @Transactional
    public void authorizeRelease(UUID messageId, AuthorizeReleaseV1 command) {
        EscrowPayment escrow = escrows.findByCampaignIdForUpdate(command.campaignId()).orElse(null);
        if (escrow == null) {
            reject(null, messageId, AuthorizeReleaseV1.TYPE, command.campaignId(), "NO_ESCROW");
            return;
        }
        if (stale(escrow, messageId, AuthorizeReleaseV1.TYPE, command.campaignVersion())) {
            return;
        }
        if (heldRefundAuthorized(escrow)) {
            reject(escrow, messageId, AuthorizeReleaseV1.TYPE, command.campaignId(), "REFUND_ALREADY_AUTHORIZED");
            return;
        }
        Optional<EscrowReleaseOperation> existing = operations.findByEscrowId(escrow.getId());
        if (existing.isPresent()) {
            // Replaying a real authorization is harmless (even after later payout processing); a different one is not.
            EscrowReleaseOperation operation = existing.get();
            escrow.acceptCampaignVersion(command.campaignVersion());
            if (!sameAuthorization(operation, command, escrow)) {
                reject(escrow, messageId, AuthorizeReleaseV1.TYPE, command.campaignId(), "DIFFERENT_RELEASE_EXISTS");
            }
            return;
        }
        if (escrow.getStatus() == EscrowStatus.PENDING) {
            // The hold lags (design R9): not rejected and not lost. The consumer retries this later.
            throw new RetryLaterException("Escrow " + escrow.getId() + " of campaign " + command.campaignId()
                    + " is still PENDING; the release is retried after the hold.");
        }
        escrow.acceptCampaignVersion(command.campaignVersion());
        if (escrow.getStatus() != EscrowStatus.HELD || escrow.getAmountCents() != command.amountCents()) {
            reject(escrow, messageId, AuthorizeReleaseV1.TYPE, command.campaignId(),
                    escrow.getStatus() != EscrowStatus.HELD ? "ESCROW_NOT_HELD:" + escrow.getStatus()
                            : "AMOUNT_MISMATCH");
            return;
        }
        Instant now = now();
        ReleaseAuthorizationSource source = ReleaseAuthorizationSource.valueOf(command.source());
        // V10's entity snapshots Money.percent(15) and subtracts the fee once, preserving every cent.
        EscrowReleaseOperation operation = operations.saveAndFlush(new EscrowReleaseOperation(escrow.getId(),
                command.submissionId(), command.reviewId(), source, escrow.getAmountCents(), now));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("campaignId", command.campaignId());
        details.put("escrowId", escrow.getId());
        details.put("submissionId", command.submissionId());
        if (command.reviewId() != null) {
            details.put("reviewId", command.reviewId());
        }
        details.put("source", source.name());
        details.put("amountCents", operation.getOriginalAmountCents());
        details.put("feeCents", operation.getFeeCents());
        details.put("creatorNetCents", operation.getCreatorNetCents());
        audit.record("ESCROW_RELEASE_AUTHORIZED", "escrow_release_operation", operation.getId(), details);
        outbox.write(PaymentReleaseAuthorizedV1.TYPE, PaymentReleaseAuthorizedV1.VERSION, "escrow_payment",
                String.valueOf(escrow.getId()), null, new PaymentReleaseAuthorizedV1(command.campaignId(),
                        escrow.getId(), operation.getId(), source.name(), operation.getOriginalAmountCents(),
                        operation.getFeeCents(), operation.getCreatorNetCents()));
    }

    @Override
    @Transactional
    public void refundEscrow(UUID messageId, RefundEscrowV1 command) {
        try {
            refunds.refundEscrow(command);
        } catch (RefundRejectedException exception) {
            reject(escrows.findByCampaignId(command.campaignId()).orElse(null),
                    messageId, RefundEscrowV1.TYPE, command.campaignId(),
                    exception.getMessage());
        }
    }

    private static boolean sameAuthorization(EscrowReleaseOperation operation, AuthorizeReleaseV1 command,
                                             EscrowPayment escrow) {
        return operation.getAuthorizationSource().name().equals(command.source())
                && Objects.equals(operation.getSubmissionId(), command.submissionId())
                && Objects.equals(operation.getReviewId(), command.reviewId())
                && operation.getOriginalAmountCents() == escrow.getAmountCents();
    }

    @Override
    @Transactional
    public void freezeEscrow(UUID messageId, FreezeEscrowV1 command) {
        EscrowPayment escrow = escrows.findByCampaignIdForUpdate(command.campaignId()).orElse(null);
        if (escrow == null) {
            reject(null, messageId, FreezeEscrowV1.TYPE, command.campaignId(), "NO_ESCROW");
            return;
        }
        if (stale(escrow, messageId, FreezeEscrowV1.TYPE, command.campaignVersion())) {
            return;
        }
        if (heldRefundAuthorized(escrow)) {
            reject(escrow, messageId, FreezeEscrowV1.TYPE, command.campaignId(), "REFUND_ALREADY_AUTHORIZED");
            return;
        }
        if (operations.findByEscrowId(escrow.getId()).isPresent()) {
            // Campaign's irrevocable release authorization makes this impossible; if it ever happens, nothing moves.
            escrow.acceptCampaignVersion(command.campaignVersion());
            reject(escrow, messageId, FreezeEscrowV1.TYPE, command.campaignId(), "RELEASE_ALREADY_AUTHORIZED");
            return;
        }
        switch (escrow.getStatus()) {
            case FROZEN -> escrow.acceptCampaignVersion(command.campaignVersion()); // an identical retry
            case PENDING -> throw new RetryLaterException("Escrow " + escrow.getId() + " of campaign "
                    + command.campaignId() + " is still PENDING; the freeze is retried after the hold.");
            case HELD -> {
                Instant now = now();
                escrow.freeze(now);
                escrow.acceptCampaignVersion(command.campaignVersion());
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("campaignId", command.campaignId());
                if (command.reviewId() != null) {
                    details.put("reviewId", command.reviewId());
                }
                details.put("reason", command.reason());
                details.put("previousStatus", EscrowStatus.HELD.name());
                details.put("status", EscrowStatus.FROZEN.name());
                audit.record("ESCROW_FROZEN", "escrow_payment", escrow.getId(), details);
                outbox.write(PaymentEscrowFrozenV1.TYPE, PaymentEscrowFrozenV1.VERSION, "escrow_payment",
                        String.valueOf(escrow.getId()), null, new PaymentEscrowFrozenV1(command.campaignId(),
                                escrow.getId(), now, command.campaignVersion()));
            }
            default -> {
                escrow.acceptCampaignVersion(command.campaignVersion());
                reject(escrow, messageId, FreezeEscrowV1.TYPE, command.campaignId(),
                        "ESCROW_NOT_HELD:" + escrow.getStatus());
            }
        }
    }

    @Override
    @Transactional
    public void closePaymentWindow(UUID messageId, ClosePaymentWindowV1 command) {
        EscrowPayment escrow = escrows.findByCampaignIdForUpdate(command.campaignId()).orElse(null);
        if (escrow == null) {
            return; // nobody started paying: nothing to close
        }
        if (stale(escrow, messageId, ClosePaymentWindowV1.TYPE, command.campaignVersion())) {
            return;
        }
        escrow.acceptCampaignVersion(command.campaignVersion());
        boolean returnedWithoutHold = escrow.getStatus() == EscrowStatus.REFUNDED && escrow.getHeldAt() == null;
        if (escrow.getStatus() != EscrowStatus.PENDING && !returnedWithoutHold) {
            return; // money is held or on its way out: closing the window is not payment's business then
        }
        // Unfinished attempts are closed, so a late answer for them is recorded as not held (campaign refuses at activation).
        for (PaymentTransaction open : transactions.findByEscrowIdAndTypeAndStatusOrderByIdDesc(escrow.getId(),
                PaymentTransactionType.CHARGE, PaymentTransactionStatus.PENDING)) {
            if (open.getActivationOutcome() == null) {
                open.fail();
            }
        }
    }

    private boolean heldRefundAuthorized(EscrowPayment escrow) {
        return escrow.getStatus() == EscrowStatus.HELD
                && refundOperations.existsByEscrowIdAndReasonNot(escrow.getId(), EscrowRefundOperation.NOT_HELD_RETURN);
    }

    private boolean stale(EscrowPayment escrow, UUID messageId, String type, long campaignVersion) {
        if (!escrow.isStale(campaignVersion)) {
            return false;
        }
        LOGGER.info("Dropping stale command {} ({}): version {} is not newer than {} on escrow {}.", messageId, type,
                campaignVersion, escrow.getLastCampaignVersion(), escrow.getId());
        audit.record("PAYMENT_COMMAND_STALE", "escrow_payment", escrow.getId(), Map.of(
                "commandMessageId", messageId.toString(), "commandType", type, "campaignVersion", campaignVersion,
                "lastCampaignVersion", escrow.getLastCampaignVersion()));
        return true;
    }

    private void reject(EscrowPayment escrow, UUID messageId, String type, long campaignId, String reason) {
        LOGGER.error("ALERT: payment rejects command {} ({}) for campaign {}: {}", messageId, type, campaignId, reason);
        audit.record("PAYMENT_COMMAND_REJECTED", "escrow_payment", escrow == null ? null : escrow.getId(), Map.of(
                "campaignId", campaignId, "commandMessageId", messageId.toString(), "commandType", type,
                "reason", reason));
        outbox.write(PaymentCommandRejectedV1.TYPE, PaymentCommandRejectedV1.VERSION, "campaign",
                String.valueOf(campaignId), null,
                new PaymentCommandRejectedV1(campaignId, messageId.toString(), type, reason));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
