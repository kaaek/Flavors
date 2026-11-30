package com.flavors.payment.service.impl;

import com.flavors.dto.CurrentUser;
import com.flavors.entity.Notification;
import com.flavors.notification.api.NotificationWritePort;
import com.flavors.payment.config.ConditionalOnPaymentExecution;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import com.flavors.payment.provider.PayoutRequest;
import com.flavors.payment.provider.PayoutResult;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.ReleaseAuthorizationState;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.contracts.events.v1.PaymentEscrowReleasedV1;
import com.flavors.contracts.events.v1.PaymentPayoutConfirmedV1;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.payment.enums.ReleaseAuthorizationSource;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.service.AuditLogger;
import com.flavors.payment.service.EscrowPayoutService;
import com.flavors.payment.service.EscrowSettlementService;
import com.flavors.util.Money;
import com.flavors.payment.provider.PayoutProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@ConditionalOnPaymentExecution
public class EscrowPayoutServiceImpl implements EscrowPayoutService {
    private static final Logger LOGGER = LoggerFactory.getLogger(EscrowPayoutServiceImpl.class);
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final int REVIEW_THRESHOLD = 10;
    private static final int AUTHORIZATION_ALERT_THRESHOLD = 10;
    private static final Duration MAX_BACKOFF = Duration.ofHours(1);
    private final CampaignFacade campaigns;
    private final EscrowPaymentRepository escrows;
    private final EscrowReleaseOperationRepository operations;
    private final PaymentTransactionRepository transactions;
    private final AuditLogger audit;
    private final NotificationWritePort notifications;
    private final OutboxWriter outbox;
    private final PayoutProvider provider;
    private final TransactionOperations tx;
    private final Clock clock;
    /** EEC-54: finishes a decided dispute when the payout of the creator's share is the last half to confirm. */
    private final EscrowSettlementService settlements;

    @Autowired
    public EscrowPayoutServiceImpl(CampaignFacade campaigns, EscrowPaymentRepository escrows,
            EscrowReleaseOperationRepository operations, PaymentTransactionRepository transactions,
            AuditLogger audit, NotificationWritePort notifications, OutboxWriter outbox, PayoutProvider provider,
            TransactionOperations tx, EscrowSettlementService settlements) {
        this(campaigns, escrows, operations, transactions, audit, notifications, outbox, provider, tx,
                Clock.systemUTC(), settlements);
    }

    EscrowPayoutServiceImpl(CampaignFacade campaigns, EscrowPaymentRepository escrows,
            EscrowReleaseOperationRepository operations, PaymentTransactionRepository transactions,
            AuditLogger audit, NotificationWritePort notifications, OutboxWriter outbox, PayoutProvider provider,
            TransactionOperations tx, Clock clock, EscrowSettlementService settlements) {
        this.campaigns = campaigns; this.escrows = escrows; this.operations = operations;
        this.transactions = transactions; this.audit = audit; this.outbox = outbox;
        this.notifications = notifications;
        this.provider = provider; this.tx = tx; this.clock = clock; this.settlements = settlements;
    }

    /** Records a payout claim prepared under a database lock.
 * The lease must be verified before contacting the provider.
 */
    public record Preparation(long campaignId, long escrowId, long operationId, UUID leaseToken,
                            boolean dispatch, PayoutRequest request, String providerRef) {}
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int processPendingPayouts() {
        if (!provider.available()) return 0;
        int processed = 0;
        for (long id : operations.findDuePayoutIds(now(), PageRequest.of(0, 100))) {
            try {
                if (processOperation(id)) processed++;
            } catch (RuntimeException e) {
                LOGGER.warn("Payout processing failed for operation {} ({}); durable state retained.",
                        id, e.getClass().getSimpleName());
            }
        }
        return processed;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean processOperation(long operationId) {
        if (!provider.available()) return false;
        var snapshot = operations.findById(operationId).orElse(null);
        if (snapshot == null || snapshot.getStatus() == PayoutStatus.CONFIRMED) return false;
        var escrow = escrows.findById(snapshot.getEscrowId()).orElseThrow();
        // Pre-dispatch check (saga S4, fail closed): before money can leave, campaign must still say this release is
        // authorized, and for the same submission and review. Only a dispatch needs it: a query moves no money. Nothing is
        // leased yet, so a "no" records only the failed check and the next run asks again. Authorization is
        // irrevocable on campaign (nothing can revoke it after this answer), so the answer cannot go stale.
        Long creatorId = null;
        if (requiresDispatch(snapshot)) {
            creatorId = authorizedCreator(escrow.getCampaignId(), snapshot);
            if (creatorId == null) {
                tx.executeWithoutResult(s -> recordFailedAuthorizationCheck(escrow.getId(), snapshot));
                return false;
            }
        }
        Long payee = creatorId;
        UUID token = UUID.randomUUID();
        // Database locks and lease token prevent duplicate preparation.
        // The provider uses the stable operation key.
        Preparation claim = tx.execute(s ->prepare(escrow.getCampaignId(), snapshot.getEscrowId(), operationId, token, payee));
        if (claim == null) return false;
        // Never replay a cached preparation as an external action. Verify its live lease after commit.
        if (!Boolean.TRUE.equals(tx.execute(s -> ownsClaim(claim)))) return false;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Payout provider calls must be outside database transactions.");
        }
        PayoutResult result;
        try {
            result = claim.dispatch() ? provider.submit(claim.request())
                    : provider.query(claim.request(), claim.providerRef());
        } catch (RuntimeException e) {
            result = PayoutResult.unknown(claim.request()); // Timeouts/errors cannot prove a transfer failed.
        }
        PayoutResult received = result;
        boolean applied = Boolean.TRUE.equals(tx.execute(s -> apply(claim, received)));
        return applied;
        }

    /**
     * Asks campaign whether this release is still authorized. Returns who is paid, or null when payment must not
     * dispatch: campaign says no, says something else, or does not answer.
     */
    private Long authorizedCreator(long campaignId, EscrowReleaseOperation operation) {
        ReleaseAuthorizationState state;
        try {
            state = campaigns.releaseAuthorization(campaignId);
        } catch (RuntimeException e) {
            LOGGER.warn("Payout {} not dispatched: campaign {} did not confirm the authorization ({}); retried later.",
                    operation.getId(), campaignId, e.getClass().getSimpleName());
            return null;
        }
        boolean same = state != null && state.authorized() && state.creatorId() != null
                && operation.getAuthorizationSource().name().equals(state.source())
                && Objects.equals(operation.getSubmissionId(), state.submissionId())
                && Objects.equals(operation.getReviewId(), state.reviewId())
                && Objects.equals(operation.getDisputeId(), state.disputeId())
                && (operation.getAuthorizationSource() == ReleaseAuthorizationSource.DISPUTE_DECISION
                        // A dispute pays the creator's share of the agreed price (the percent campaign's admin chose).
                        ? state.creatorSharePercent() != null && operation.getOriginalAmountCents()
                                == Money.ofCents(state.agreedPriceCents()).percent(state.creatorSharePercent()).cents()
                        : operation.getOriginalAmountCents() == state.agreedPriceCents());
        if (!same) {
            LOGGER.warn("Payout {} not dispatched: campaign {} does not confirm this release (authorized={}); "
                    + "retried later.", operation.getId(), campaignId, state != null && state.authorized());
            return null;
        }
        return state.creatorId();
    }

    private void recordFailedAuthorizationCheck(long escrowId, EscrowReleaseOperation snapshot) {
        var escrow = escrows.findByIdForUpdate(escrowId).orElseThrow();
        var operation = operations.findByEscrowIdForUpdate(escrowId).orElseThrow();
        // A response from before a concurrent dispatch belongs to the previous failure streak.
        if (Objects.equals(operation.getId(), snapshot.getId())
                && operation.getDispatchAttempts() == snapshot.getDispatchAttempts()
                && requiresDispatch(operation)
                && operation.recordAuthorizationCheckFailure(AUTHORIZATION_ALERT_THRESHOLD)) {
            audit.record(Notification.PAYOUT_AUTHORIZATION_CHECK_FAILED, "escrow_release_operation", operation.getId(),
                    Map.of("campaignId", escrow.getCampaignId(), "failedChecks", AUTHORIZATION_ALERT_THRESHOLD));
            notifications.alertAdmins(escrow.getCampaignId(), Notification.PAYOUT_AUTHORIZATION_CHECK_FAILED,
                    "Payout operation " + operation.getId() + " for campaign " + escrow.getCampaignId()
                            + " failed " + AUTHORIZATION_ALERT_THRESHOLD
                            + " pre-dispatch authorization checks. Dispatch is blocked and will retry.");
        }
    }

    private static boolean requiresDispatch(EscrowReleaseOperation operation) {
        return operation.getStatus() == PayoutStatus.AUTHORIZED
                || (operation.getStatus() == PayoutStatus.FAILED && operation.isRetryable());
    }

    private Preparation prepare(long campaignId, long escrowId, long operationId, UUID token, Long creatorId) {
        // Payment's lock order: escrow, then the operation, then the payment transaction.
        EscrowPayment escrow = escrows.findByIdForUpdate(escrowId).orElseThrow();
        EscrowReleaseOperation operation = operations.findByEscrowIdForUpdate(escrowId).orElseThrow();
        Instant now = now();
        if (!Objects.equals(operation.getId(), operationId) || !eligible(escrow, operation)
                || operation.getStatus() == PayoutStatus.CONFIRMED
                || (operation.getLeaseUntil() != null && operation.getLeaseUntil().isAfter(now))
                || (operation.getNextAttemptAt() != null && operation.getNextAttemptAt().isAfter(now))
                || (operation.getPayoutProvider() != null && !operation.getPayoutProvider().equals(provider.name()))) {
            return null;
        }
        boolean dispatch = requiresDispatch(operation);
        if (!dispatch && operation.getStatus() != PayoutStatus.UNKNOWN && operation.getStatus() != PayoutStatus.SUBMITTED) {
            return null;
        }
        // No real beneficiary onboarding exists. Only the simulator may obtain a synthetic destination.
        if (!provider.simulated()) return null;
        // A dispatch was checked with campaign first, which also named the payee; a query reuses the pinned destination.
        String destination = dispatch ? "simulated-creator:" + creatorId : operation.getDestinationRef();
        if (destination == null || (dispatch && creatorId == null)) return null;
        if (operation.getDestinationRef() != null && !operation.getDestinationRef().equals(destination)) return null;
        PaymentTransaction payment;
        if (operation.getPaymentTransactionId() == null) {
            payment = transactions.saveAndFlush(new PaymentTransaction(escrowId, PaymentTransactionType.RELEASE,
                    operation.getCreatorNetCents(), null, operation.getOperationKey()));
        } else {
            payment = transactions.findById(operation.getPaymentTransactionId()).orElseThrow();
            validatePayment(payment, operation);
            if (dispatch && payment.getStatus() == PaymentTransactionStatus.FAILED) payment.retryPayout();
        }
        if (dispatch) {
            operation.beginDispatch(provider.name(), destination, payment.getId(), token, now.plus(LEASE), now);
        } else {
            operation.beginQuery(token, now.plus(LEASE), now);
        }
        audit.record(dispatch ? "PAYOUT_DISPATCH_PREPARED" : "PAYOUT_RECONCILIATION_STARTED",
                "escrow_release_operation", operationId, details(campaignId, operation));
        return new Preparation(campaignId, escrowId, operationId, token, dispatch,
                new PayoutRequest(operation.getOperationKey(), operation.getDestinationRef(),
                        operation.getCreatorNetCents(), operation.getCurrency()), operation.getProviderRef());
    }

    private boolean ownsClaim(Preparation claim) {
        var escrow = escrows.findByIdForUpdate(claim.escrowId()).orElseThrow();
        var operation = operations.findByEscrowIdForUpdate(claim.escrowId()).orElseThrow();
        return matchesClaim(operation, claim) && operation.getLeaseUntil().isAfter(now())
                && eligible(escrow, operation);
    }

    /**
     * Records what the provider answered for a claim this process holds. The result is recorded whenever the lease and the
     * operation's identity match: the eligibility is NOT re-run here (EEC-95 P2b, design S4 and T17). The old code dropped
     * a provider CONFIRMED when eligibility had lapsed, so money that had left was not recorded.
     */
    private boolean apply(Preparation claim, PayoutResult result) {
        var escrow = escrows.findByIdForUpdate(claim.escrowId()).orElseThrow();
        var operation = operations.findByEscrowIdForUpdate(claim.escrowId()).orElseThrow();
        if (!matchesClaim(operation, claim)) return false;
        long campaignId = claim.campaignId();
        Instant now = now();
        var payment = transactions.findById(operation.getPaymentTransactionId()).orElseThrow();
        validatePayment(payment, operation);
        if (result == null || !claim.request().equals(result.identity())) result = PayoutResult.unknown(claim.request());
        // Count reconciliation calls after the provider invocation,
        // not when the database lease was prepared.
        if (!claim.dispatch()) {
            operation.recordQuery(now);
        }
        switch (result.outcome()) {
            case CONFIRMED -> {
                operation.confirm(result.providerRef(), now);
                payment.recordPayoutReference(result.providerRef());
                payment.succeed();
                audit.record("PAYOUT_CONFIRMED", "escrow_release_operation", operation.getId(), details(campaignId, operation));
                boolean disputeShare = operation.getAuthorizationSource() == ReleaseAuthorizationSource.DISPUTE_DECISION;
                outbox.write(PaymentPayoutConfirmedV1.TYPE, PaymentPayoutConfirmedV1.VERSION, "escrow_payment",
                        String.valueOf(escrow.getId()), null, new PaymentPayoutConfirmedV1(campaignId, escrow.getId(),
                                operation.getId(), disputeShare ? "DISPUTE_SHARE" : "FULL_RELEASE",
                                operation.getFeeCents(), operation.getCreatorNetCents(), now));
                if (disputeShare) {
                    // The creator's half of a decided dispute is confirmed. The escrow gets its final amounts, once, when
                    // the refund half (if any) is confirmed too (saga S8, race R17): whichever finishes last settles.
                    if (settlements == null) {
                        throw new IllegalStateException("A dispute payout needs the settlement service.");
                    }
                    settlements.finalizeIfComplete(escrow);
                } else if (escrow.getStatus() == EscrowStatus.HELD) {
                    escrow.release(operation.getFeeCents(), operation.getCreatorNetCents(), now);
                    audit.record("ESCROW_RELEASED", "escrow_payment", escrow.getId(), details(campaignId, operation));
                    outbox.write(PaymentEscrowReleasedV1.TYPE, PaymentEscrowReleasedV1.VERSION, "escrow_payment",
                            String.valueOf(escrow.getId()), null, new PaymentEscrowReleasedV1(campaignId, escrow.getId(),
                                    operation.getFeeCents(), operation.getCreatorNetCents(), 0, now));
                } else {
                    // The money left although the escrow is not HELD (it cannot happen while campaign's authorization is
                    // irrevocable). The confirmation is recorded and campaign is told; the state is not forced.
                    LOGGER.error("ALERT: payout {} of campaign {} was confirmed while escrow {} is {}.",
                            operation.getId(), campaignId, escrow.getId(), escrow.getStatus());
                    audit.record("PAYOUT_CONFIRMED_ESCROW_STATE_UNEXPECTED", "escrow_payment", escrow.getId(),
                            details(campaignId, operation));
                }
            }
            case PENDING -> {
                operation.recordSubmitted(result.providerRef(), now);
                payment.recordPayoutReference(result.providerRef());
                operation.scheduleNextAttempt(now.plus(reconciliationBackoff(operation.getQueryAttempts())));
            }
            case UNKNOWN -> operation.recordUnknown("PROVIDER_OUTCOME_UNKNOWN",now.plus(reconciliationBackoff(operation.getQueryAttempts())),now);
            case NOT_FOUND -> {
                if (!claim.dispatch() && operation.getProviderRef() == null) {
                    // The provider confirmed no transfer exists.
                    // Allow retry using the original operation key.
                    operation.recordFailed(
                            "PROVIDER_NOT_FOUND",
                            true,
                            now.plus(Duration.ofMinutes(1)),
                            now);

                    payment.fail();

                    audit.record(
                            "PAYOUT_NOT_FOUND_RETRY_SCHEDULED",
                            "escrow_release_operation",
                            operation.getId(),
                            details(campaignId, operation));
                } else {
                    // A payout with an existing provider reference
                    // must not automatically be dispatched again.
                    operation.recordUnknown(
                            "PROVIDER_NOT_FOUND_UNEXPECTED",
                            now.plus(reconciliationBackoff(
                                    operation.getQueryAttempts())),
                            now);

                    operation.markNeedsReview(now);

                    audit.record(
                            "PAYOUT_NEEDS_REVIEW",
                            "escrow_release_operation",
                            operation.getId(),
                            details(campaignId, operation));
                }
            }
            case FAILED -> {
                operation.recordFailed("PROVIDER_DEFINITIVE_FAILURE", result.safeToRetry(),
                        result.safeToRetry() ? now.plus(Duration.ofMinutes(1)) : null, now);
                payment.fail();
            }
        }

        if (operation.getStatus() == PayoutStatus.FAILED
                && !operation.isRetryable()
                && operation.getNeedsReviewAt() == null) {

            operation.markNeedsReview(now);

            audit.record(
                    "PAYOUT_NEEDS_REVIEW",
                    "escrow_release_operation",
                    operation.getId(),
                    details(campaignId, operation));

            LOGGER.warn(
                    "Payout operation {} requires manual review: definitive failure.",
                    operation.getId());
        }


        if ((operation.getStatus() == PayoutStatus.UNKNOWN
                || operation.getStatus() == PayoutStatus.SUBMITTED)
                && operation.getQueryAttempts() >= REVIEW_THRESHOLD
                && operation.getNeedsReviewAt() == null) {

            operation.markNeedsReview(now);

            audit.record(
                    "PAYOUT_NEEDS_REVIEW",
                    "escrow_release_operation",
                    operation.getId(),
                    details(campaignId, operation));

            LOGGER.warn(
                    "Payout operation {} requires manual review after {} reconciliation attempts.",
                    operation.getId(),
                    operation.getQueryAttempts());
        }

        if (operation.getStatus() != PayoutStatus.CONFIRMED) {
            audit.record("PAYOUT_" + operation.getStatus().name(), "escrow_release_operation", operation.getId(),
                    details(campaignId, operation));
        }
        return true;
    }

    /**
     * Payment's own eligibility, from its own tables only: the operation exists (it is created only by an irrevocable
     * campaign command), the escrow still holds exactly the snapshotted amount. Campaign's say-so is the pre-dispatch check.
     */
    private boolean eligible(EscrowPayment escrow, EscrowReleaseOperation operation) {
        if (operation.getAuthorizationSource() == ReleaseAuthorizationSource.DISPUTE_DECISION) {
            // A dispute's share is paid out of the frozen escrow, and is at most the whole of it.
            return escrow.getStatus() == EscrowStatus.FROZEN
                    && operation.getOriginalAmountCents() <= escrow.getAmountCents();
        }
        return escrow.getStatus() == EscrowStatus.HELD && escrow.getAmountCents() == operation.getOriginalAmountCents();
    }

    private boolean matchesClaim(EscrowReleaseOperation operation, Preparation claim) {
        return Objects.equals(operation.getId(), claim.operationId())
                && Objects.equals(operation.getLeaseToken(), claim.leaseToken())
                && provider.name().equals(operation.getPayoutProvider())
                && claim.request().equals(new PayoutRequest(operation.getOperationKey(), operation.getDestinationRef(),
                        operation.getCreatorNetCents(), operation.getCurrency()));
    }

    private void validatePayment(PaymentTransaction payment, EscrowReleaseOperation operation) {
        if (!Objects.equals(payment.getEscrowId(), operation.getEscrowId()) || payment.getType() != PaymentTransactionType.RELEASE
                || payment.getAmountCents() != operation.getCreatorNetCents()
                || payment.getStatus() == PaymentTransactionStatus.SUCCEEDED) {
            throw new IllegalStateException("Payout transaction identity mismatch.");
        }
    }

    private Map<String, Object> details(long campaignId, EscrowReleaseOperation operation) {
        return Map.of("campaignId", campaignId, "operationId", operation.getId(), "escrowId", operation.getEscrowId(),
                "amountCents", operation.getOriginalAmountCents(), "feeCents", operation.getFeeCents(),
                "creatorNetCents", operation.getCreatorNetCents(), "simulated", provider.simulated());
    }

    private Duration reconciliationBackoff(int attempts) {
        int exponent = Math.min(Math.max(attempts - 1, 0), 6);
        long minutes = Math.min(1L << exponent, MAX_BACKOFF.toMinutes());
        return Duration.ofMinutes(minutes);
    }

    /**
     * Records administrator evidence for an escalated payout.
     * Does not confirm a transfer, release escrow, or issue a refund.
     */
    @Transactional
    public void recordManualReviewEvidence(
            long operationId,
            String evidenceReference,
            String finding) {

        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof CurrentUser)
                || authentication.getAuthorities().stream()
                        .noneMatch(authority ->
                                "ROLE_ADMIN".equals(authority.getAuthority()))) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Administrator access is required.");
        }

        if (evidenceReference == null || evidenceReference.isBlank()
                || finding == null || finding.isBlank()) {
            throw new IllegalArgumentException(
                    "Evidence reference and finding are required.");
        }

        EscrowReleaseOperation snapshot =
                operations.findById(operationId).orElseThrow();

        EscrowPayment escrow =
                escrows.findByIdForUpdate(snapshot.getEscrowId()).orElseThrow();

        EscrowReleaseOperation operation =
                operations.findByEscrowIdForUpdate(escrow.getId()).orElseThrow();

        if (!Objects.equals(operation.getId(), operationId)
                || operation.getNeedsReviewAt() == null
                || operation.getStatus() == PayoutStatus.CONFIRMED
                // A full release waits on a HELD escrow; a dispute's share waits on a FROZEN one (EEC-54).
                || !(escrow.getStatus() == EscrowStatus.HELD
                        || (escrow.getStatus() == EscrowStatus.FROZEN
                                && operation.getAuthorizationSource() == ReleaseAuthorizationSource.DISPUTE_DECISION))) {
            throw new IllegalStateException(
                    "This payout is not eligible for manual review.");
        }

        audit.record(
                "PAYOUT_MANUAL_REVIEW_EVIDENCE",
                "escrow_release_operation",
                operation.getId(),
                Map.of(
                        "campaignId", escrow.getCampaignId(),
                        "operationId", operation.getId(),
                        "escrowId", escrow.getId(),
                        "evidenceReference", evidenceReference,
                        "finding", finding
                )
        );
    }

    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }
}
