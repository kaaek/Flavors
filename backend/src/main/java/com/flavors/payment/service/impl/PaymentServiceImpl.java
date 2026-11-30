package com.flavors.payment.service.impl;

import com.flavors.payment.config.ConditionalOnPaymentExecution;
import com.flavors.payment.dto.EscrowResponse;
import com.flavors.payment.provider.HostedPaymentRequest;
import com.flavors.payment.provider.HostedPaymentSession;
import com.flavors.payment.dto.PaymentAttempt;
import com.flavors.payment.dto.PaymentResult;
import com.flavors.payment.dto.PaymentStartResponse;
import com.flavors.campaign.api.ActivationResult;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignPayability;
import com.flavors.campaign.api.CampaignPaymentState;
import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.contracts.events.v1.PaymentChargeFailedV1;
import com.flavors.contracts.events.v1.PaymentChargeReceivedNotHeldV1;
import com.flavors.contracts.events.v1.PaymentEscrowHeldV1;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.entity.Notification;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.payment.provider.ProviderPaymentStatus;
import com.flavors.exception.CampaignResponseStateException;
import com.flavors.exception.PaymentAlreadyPaidException;
import com.flavors.exception.PaymentNotFoundException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.repository.NotificationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.service.AuditLogger;
import com.flavors.service.IdempotencyService;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.provider.PaymentProvider;
import com.flavors.payment.service.PaymentService;
import com.flavors.payment.provider.PayoutProvider;
import com.flavors.payment.mapper.EscrowMapper;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Paying for a campaign and the escrow (UC-F7.1). Design: docs/Architecture.md §17 and, since EEC-95 P2b, saga S1 of
 * docs/EEC-95-money-flow-design.md.
 *
 * <p>The provider is only asked for the status, never trusted: a callback or the browser's return only makes Flavors ask.
 * Payment no longer takes the campaign's row lock or changes the campaign: <em>campaign decides, payment executes</em>.
 * When a charge is paid, payment asks campaign to activate (a synchronous call that campaign decides under its own lock:
 * {@code ACTIVATED}, {@code ALREADY_ACTIVATED} or {@code REFUSED}), then holds the escrow or records the money as received
 * but not held, under the escrow row lock (payment's own lock). A repeated or concurrent answer finds the work already done.
 */
@Service
@ConditionalOnPaymentExecution
public class PaymentServiceImpl implements PaymentService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentServiceImpl.class);

    /** Every amount is USD (FR-F7.2). */
    static final String CURRENCY = "USD";

    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 200;
    private static final int MAX_SETTLE_ROUNDS = 3;
    /** The sweep only looks at attempts this young: anything older was closed with its payment window. */
    private static final long RECONCILE_LOOKBACK_DAYS = 10;
    private static final String DEMO_REFERENCE_PREFIX = "demo:";

    private final CampaignFacade campaigns;
    private final EscrowPaymentRepository escrows;
    private final PaymentTransactionRepository transactions;
    private final NotificationRepository notifications;
    private final AuditLogger auditLogger;
    private final IdempotencyService idempotency;
    private final PaymentProvider provider;
    private final TransactionOperations tx;
    private final String appBaseUrl;
    private final Clock clock;
    private final EscrowReleaseOperationRepository releases;
    private final EscrowMapper escrowMapper;
    private final PayoutProvider payouts;
    private final OutboxWriter outbox;

    @Autowired
    public PaymentServiceImpl(CampaignFacade campaigns, EscrowPaymentRepository escrows,
                              PaymentTransactionRepository transactions, NotificationRepository notifications,
                              AuditLogger auditLogger, IdempotencyService idempotency, PaymentProvider provider,
                              TransactionOperations tx, @Value("${flavors.app.base-url}") String appBaseUrl,
                              EscrowReleaseOperationRepository releases, EscrowMapper escrowMapper, PayoutProvider payouts,
                              OutboxWriter outbox) {
        this(campaigns, escrows, transactions, notifications, auditLogger, idempotency, provider, tx, appBaseUrl,
                Clock.systemUTC(), releases, escrowMapper, payouts, outbox);
    }

    PaymentServiceImpl(CampaignFacade campaigns, EscrowPaymentRepository escrows,
                       PaymentTransactionRepository transactions, NotificationRepository notifications,
                       AuditLogger auditLogger, IdempotencyService idempotency, PaymentProvider provider,
                       TransactionOperations tx, String appBaseUrl, Clock clock,
                       EscrowReleaseOperationRepository releases, EscrowMapper escrowMapper, PayoutProvider payouts,
                       OutboxWriter outbox) {
        this.outbox = outbox;
        this.campaigns = campaigns;
        this.escrows = escrows;
        this.transactions = transactions;
        this.notifications = notifications;
        this.auditLogger = auditLogger;
        this.idempotency = idempotency;
        this.provider = provider;
        this.tx = tx;
        this.appBaseUrl = stripTrailingSlash(appBaseUrl);
        this.clock = clock;
        this.releases = releases;
        this.escrowMapper = escrowMapper;
        this.payouts = payouts;
    }

    @Override
    public PaymentStartResponse startPayment(long brandId, long campaignId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new ValidationFailedException("Idempotency-Key",
                    "Send an Idempotency-Key header of 1 to " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters.");
        }

        // The row changes happen in the idempotency transaction; the provider call comes after it, because an
        // external call can't be rolled back (docs/Architecture.md §7). Calling the provider again for the same
        // attempt is safe: its reference is fixed.
        AtomicBoolean ran = new AtomicBoolean();
        AtomicBoolean created = new AtomicBoolean();
        PaymentAttempt attempt = idempotency.execute("brand-payment:" + brandId, idempotencyKey,
                "campaign:" + campaignId,
                () -> {
                    ran.set(true);
                    return openAttempt(brandId, campaignId, idempotencyKey, created);
                }, PaymentAttempt.class);
        // An attempt this very call created cannot have been paid yet. Any other one (an open attempt a second click
        // reuses, or the attempt of a replayed key) may have been paid at the provider while the return or callback was
        // not processed yet, so the provider is asked first, under the same rules as the callback.
        if (!(ran.get() && created.get())) {
            attempt = settleBeforeReopening(brandId, campaignId, idempotencyKey, attempt);
        }
        if (!usesConfiguredProvider(attempt.reference())) {
            throw new CampaignResponseStateException("This payment was started with a different provider.");
        }
        assertStillPayable(brandId, campaignId, attempt.transactionId());

        HostedPaymentSession session = provider.startHostedPayment(new HostedPaymentRequest(
                attempt.reference(),
                attempt.amountCents(),
                CURRENCY,
                "Flavors campaign " + campaignId,
                appBaseUrl + "/api/public/payments/callback?externalId=" + attempt.reference(),
                appBaseUrl + "/api/public/payments/return?externalId=" + attempt.reference()));
        return new PaymentStartResponse(session.checkoutUrl());
    }

    /** What a Pay click does with an attempt that may already have been paid, from the provider's answer. */
    enum StartAction {
        /** Paid in time and held through the normal path: no new checkout. */
        ALREADY_PAID,
        /** Paid, but after the window: recorded, not held, no new checkout. */
        RECEIVED_NOT_HELD,
        /** Still waiting for the payer: reopen the same checkout. */
        REOPEN,
        /** The provider ended that attempt without payment: open a fresh one. */
        NEW_ATTEMPT
    }

    static StartAction actionFor(PaymentResult result) {
        return switch (result.status()) {
            case SUCCEEDED -> result.held() ? StartAction.ALREADY_PAID : StartAction.RECEIVED_NOT_HELD;
            case FAILED -> StartAction.NEW_ATTEMPT;
            case PENDING -> StartAction.REOPEN;
        };
    }

    /**
     * Asks the provider about a reused attempt before its checkout is opened again. A provider error is not an answer:
     * it propagates (a retryable 502), so the click opens nothing and no second charge can follow.
     */
    private PaymentAttempt settleBeforeReopening(long brandId, long campaignId, String idempotencyKey,
                                                 PaymentAttempt attempt) {
        PaymentAttempt current = attempt;
        for (int round = 0; round < MAX_SETTLE_ROUNDS; round++) {
            PaymentResult result = reconcile(current.reference()).orElseThrow(PaymentNotFoundException::new);
            switch (actionFor(result)) {
                case ALREADY_PAID -> throw new PaymentAlreadyPaidException();
                case RECEIVED_NOT_HELD -> throw new CampaignResponseStateException(
                        "Your payment arrived after the time to pay ended, so it was not held.");
                case REOPEN -> {
                    return current;
                }
                case NEW_ATTEMPT -> {
                    AtomicBoolean created = new AtomicBoolean();
                    current = tx.execute(s -> openAttempt(brandId, campaignId, idempotencyKey, created));
                    if (created.get()) {
                        return current;
                    }
                }
            }
        }
        throw new CampaignResponseStateException("Another payment is being processed. Try again in a moment.");
    }

    /** A replayed key returns the attempt of its first call, so the live campaign and attempt are checked again. */
    private void assertStillPayable(long brandId, long campaignId, long transactionId) {
        CampaignPayability payability = campaigns.payability(brandId, campaignId, clock.instant());
        if (!payability.payable()) {
            throw new CampaignResponseStateException("This can't be paid now: the payment window has closed.");
        }
        tx.execute(s -> {
            PaymentTransaction live = transactions.findById(transactionId).orElseThrow(PaymentNotFoundException::new);
            if (live.getStatus() != PaymentTransactionStatus.PENDING) {
                throw new CampaignResponseStateException("This payment attempt already ended. Start a new payment.");
            }
            return Boolean.TRUE;
        });
    }

    /** Runs inside the idempotency transaction: database work only. */
    private PaymentAttempt openAttempt(long brandId, long campaignId, String idempotencyKey, AtomicBoolean created) {
        Instant now = clock.instant();
        // No campaign lock is held (saga S1, step 1): the answer can be stale, which is harmless because activation is
        // where campaign decides. Payment's own lock makes two first clicks take turns.
        escrows.lockPaymentsOfCampaign(campaignId);
        CampaignPayability campaign = campaigns.payability(brandId, campaignId, now);
        if (campaign.status() != CampaignStatus.AWAITING_PAYMENT) {
            throw new CampaignResponseStateException(
                    "This can't be paid: the campaign is " + campaign.status() + ", not AWAITING_PAYMENT.");
        }
        if (!campaign.payable()) {
            throw new CampaignResponseStateException("The time to pay for this campaign has passed.");
        }

        EscrowPayment escrow = escrows.findByCampaignIdForUpdate(campaignId).orElse(null);
        if (escrow == null) {
            escrow = escrows.save(new EscrowPayment(campaignId,
                    Objects.requireNonNull(campaign.agreedPriceCents()), provider.name(), now));
        } else if (DemoPaymentProvider.NAME.equals(escrow.getProvider()) != (provider instanceof DemoPaymentProvider)) {
            throw new CampaignResponseStateException("This payment was started with a different provider.");
        }

        // One open attempt at a time: a second Pay click (a second key) reuses the open attempt, so nobody is charged twice.
        PaymentTransaction open = transactions
                .findByEscrowIdAndTypeAndStatusOrderByIdDesc(escrow.getId(), PaymentTransactionType.CHARGE,
                        PaymentTransactionStatus.PENDING)
                .stream().findFirst().orElse(null);
        if (open == null) {
            String reference = UUID.randomUUID().toString();
            if (provider instanceof DemoPaymentProvider) {
                reference = DEMO_REFERENCE_PREFIX + reference;
            }
            open = transactions.save(new PaymentTransaction(escrow.getId(), PaymentTransactionType.CHARGE,
                    escrow.getAmountCents(), reference, idempotencyKey));
            escrow.attachProviderPayment(reference, now);
            created.set(true);
            auditLogger.record("PAYMENT_STARTED", "campaign", campaignId, Map.of("transactionId", open.getId()));
        }
        return new PaymentAttempt(open.getId(), open.getProviderRef(), escrow.getAmountCents(), open.getStatus());
    }

    @Override
    public Optional<PaymentResult> reconcile(String reference) {
        Optional<PaymentTransaction> known =
        transactions.findByProviderRefAndType(
                reference, PaymentTransactionType.CHARGE);
        if (known.isEmpty()) {
            return Optional.empty();
        }
        if (known.get().getStatus() == PaymentTransactionStatus.SUCCEEDED
                && known.get().getActivationOutcome() != null) {
            // Already recorded: a repeated callback needs no provider call and records nothing new.
            return resultFor(reference);
        }
        if (!usesConfiguredProvider(reference)) {
            return resultFor(reference);
        }

        // Outside any transaction: the provider call must not hold a lock.
        ProviderPaymentStatus status = provider.queryStatus(reference, known.get().getAmountCents(), CURRENCY);
        try {
            return applyStatus(reference, status);
        } catch (CampaignUnavailableException e) {
            // Campaign did not answer, so the charge stays unmarked (design S1, failure and timeout): the callback still
            // answers 200, the return page says "pending", and the sweep asks again every five minutes.
            LOGGER.warn("Campaign did not answer for payment {}; it stays pending and is retried: {}", reference,
                    e.getMessage());
            return resultFor(reference);
        }
    }

    private boolean usesConfiguredProvider(String reference) {
        return reference.startsWith(DEMO_REFERENCE_PREFIX) == (provider instanceof DemoPaymentProvider);
    }

    /** What the provider's answer means for a charge (saga S1, steps 2 to 4). Not a transaction itself. */
    private Optional<PaymentResult> applyStatus(String reference, ProviderPaymentStatus status) {
        Optional<Long> campaignId = transactions.findChargeCampaignIdByProviderRef(reference);
        if (campaignId.isEmpty()) {
            return Optional.empty();
        }
        if (status == ProviderPaymentStatus.PENDING) {
            return resultFor(reference);
        }
        if (status == ProviderPaymentStatus.FAILED) {
            return tx.execute(s -> applyFailure(reference, campaignId.get()));
        }
        // PAID. A second PAID for a payment already decided is the same payment (EX-F7.1.3): nothing more happens.
        PaymentTransaction charge = transactions.findByProviderRefAndType(reference, PaymentTransactionType.CHARGE)
                .orElseThrow(PaymentNotFoundException::new);
        if (charge.getActivationOutcome() != null) {
            return resultFor(reference);
        }
        // Step 3: campaign decides, under its own lock and transaction; none of payment's locks is held meanwhile.
        ActivationResult activation = campaigns.activate(campaignId.get(), charge.getId(), charge.getAmountCents());
        return tx.execute(s -> applyActivation(reference, campaignId.get(), activation));
    }

    /** The provider ended the attempt without payment. Locks the escrow, then the charge. */
    private Optional<PaymentResult> applyFailure(String reference, long campaignId) {
        PaymentTransaction found = transactions.findByProviderRefAndType(reference, PaymentTransactionType.CHARGE)
                .orElseThrow(PaymentNotFoundException::new);
        escrows.findByIdForUpdate(found.getEscrowId()).orElseThrow(PaymentNotFoundException::new);
        // Read after the lock: a concurrent answer that committed first is visible now.
        PaymentTransaction payment = transactions.findByProviderRefAndType(reference, PaymentTransactionType.CHARGE)
                .orElseThrow(PaymentNotFoundException::new);
        if (payment.getStatus() == PaymentTransactionStatus.PENDING) {
            payment.fail();
            auditLogger.record("PAYMENT_FAILED", "campaign", campaignId, Map.of("transactionId", payment.getId()));
            outbox.write(PaymentChargeFailedV1.TYPE, PaymentChargeFailedV1.VERSION, "escrow_payment",
                    String.valueOf(payment.getEscrowId()), null,
                    new PaymentChargeFailedV1(campaignId, payment.getId(), clock.instant()));
        }
        return Optional.of(resultOf(campaignId, payment));
    }

    /**
     * Step 4, in a local transaction under the escrow lock: record campaign's decision about a paid charge, once. An
     * accepted charge holds the escrow; a refused one is recorded as received but not held (and returned, S9).
     */
    private Optional<PaymentResult> applyActivation(String reference, long campaignId, ActivationResult activation) {
        PaymentTransaction found = transactions.findByProviderRefAndType(reference, PaymentTransactionType.CHARGE)
                .orElseThrow(PaymentNotFoundException::new);
        EscrowPayment escrow = escrows.findByIdForUpdate(found.getEscrowId()).orElseThrow(PaymentNotFoundException::new);
        // Read after the lock: a concurrent answer that committed first is visible now, and the decision is written once.
        PaymentTransaction payment = transactions.findByProviderRefAndType(reference, PaymentTransactionType.CHARGE)
                .orElseThrow(PaymentNotFoundException::new);
        if (payment.getActivationOutcome() != null) {
            return Optional.of(resultOf(campaignId, payment));
        }
        Instant now = clock.instant();
        CampaignPaymentState campaign = campaigns.paymentState(campaignId);
        payment.succeed();
        if (activation.accepted()) {
            payment.recordActivation(true, null);
            holdEscrow(escrow, payment, campaign, now);
        } else {
            payment.recordActivation(false, activation.reason());
            // Campaign does not want this money: it is recorded, not held, and has to go back to the payer.
            LOGGER.warn("Payment {} was received for campaign {} in status {} and refused ({}); not held.",
                    payment.getId(), campaign.id(), campaign.status(), activation.reason());
            auditLogger.record("PAYMENT_NOT_HELD", "campaign", campaign.id(), Map.of(
                    "transactionId", payment.getId(),
                    "campaignStatus", campaign.status().name(),
                    "refusalReason", activation.reason()));
            outbox.write(PaymentChargeReceivedNotHeldV1.TYPE, PaymentChargeReceivedNotHeldV1.VERSION, "escrow_payment",
                    String.valueOf(escrow.getId()), null, new PaymentChargeReceivedNotHeldV1(campaign.id(), escrow.getId(),
                            payment.getId(), payment.getAmountCents(), activation.reason(), now));
            // Only the demo provider can return it today (no refund capability exists elsewhere: design Q2).
            if (provider instanceof DemoPaymentProvider demo && DemoPaymentProvider.NAME.equals(escrow.getProvider())
                    && escrow.getStatus() == EscrowStatus.PENDING) {
                String refundReference = demo.refund(reference, payment.getAmountCents(), CURRENCY);
                PaymentTransaction refund = new PaymentTransaction(escrow.getId(), PaymentTransactionType.REFUND,
                        payment.getAmountCents(), refundReference, null);
                refund.succeed();
                transactions.save(refund);
                escrow.refundUnheldCharge(now);
                auditLogger.record("PAYMENT_REFUNDED", "campaign", campaign.id(), Map.of(
                        "transactionId", refund.getId(), "chargeTransactionId", payment.getId()));
            }
        }
        return Optional.of(resultOf(campaign.id(), payment));
    }

    /** The escrow becomes HELD for this charge, with the notifications and the event. */
    private void holdEscrow(EscrowPayment escrow, PaymentTransaction payment, CampaignPaymentState campaign, Instant now) {
        if (escrow.getStatus() != EscrowStatus.PENDING) {
            return; // held already (a repair delivered after the normal path): nothing to do
        }
        escrow.hold(now);
        auditLogger.record("ESCROW_HELD", "campaign", campaign.id(), Map.of("transactionId", payment.getId()));
        outbox.write(PaymentEscrowHeldV1.TYPE, PaymentEscrowHeldV1.VERSION, "escrow_payment",
                String.valueOf(escrow.getId()), null, new PaymentEscrowHeldV1(campaign.id(), escrow.getId(),
                        escrow.getAmountCents(), payment.getId(), now));
        String message = "The payment for campaign " + campaign.name()
                + " is held in escrow, and the campaign is active.";
        notify(campaign.brandId(), campaign, Notification.ESCROW_HELD, message);
        notify(campaign.creatorId(), campaign, Notification.ESCROW_HELD, message);
    }

    /**
     * Repair (design R4): campaign activated for this charge, but payment did not hold (it crashed between campaign's
     * answer and its own commit). Runs the same step 4 for an {@code ACTIVATED} decision. Safe to repeat.
     */
    @Override
    @Transactional
    public void repairActivatedCharge(long chargeTransactionId) {
        PaymentTransaction found = transactions.findById(chargeTransactionId).orElse(null);
        if (found == null || found.getType() != PaymentTransactionType.CHARGE) {
            LOGGER.warn("campaign.activated names charge {}, which payment does not know.", chargeTransactionId);
            return;
        }
        EscrowPayment escrow = escrows.findByIdForUpdate(found.getEscrowId()).orElseThrow(PaymentNotFoundException::new);
        PaymentTransaction payment = transactions.findById(chargeTransactionId).orElseThrow();
        if (payment.getActivationOutcome() != null) {
            return;
        }
        Long campaignId = escrow.getCampaignId();
        Instant now = clock.instant();
        CampaignPaymentState campaign = campaigns.paymentState(campaignId);
        payment.succeed();
        payment.recordActivation(true, null);
        holdEscrow(escrow, payment, campaign, now);
        auditLogger.record("ESCROW_HOLD_REPAIRED", "campaign", campaignId, Map.of("transactionId", payment.getId()));
    }

    private Optional<PaymentResult> resultFor(String reference) {
        return transactions
                .findChargeCampaignIdByProviderRef(reference)
                .flatMap(campaignId ->
                        transactions.findByProviderRefAndType(
                                reference, PaymentTransactionType.CHARGE)
                                .map(payment -> resultOf(campaignId, payment)));
    }


    /** Held only when the escrow is held: a payment recorded after Timer B is SUCCEEDED but not held. */
    private PaymentResult resultOf(Long campaignId, PaymentTransaction payment) {
        boolean held = escrows.findById(payment.getEscrowId())
                .map(e -> e.getStatus() == EscrowStatus.HELD)
                .orElse(false);
        return new PaymentResult(campaignId, payment.getStatus(), held);
    }

    @Override
    public int reconcileOpenPayments(Duration olderThan) {
        Instant before = clock.instant().minus(olderThan);
        int checked = 0;
        for (String reference : transactions.findReferencesToReconcile(PaymentTransactionStatus.PENDING, before,
                before.minus(Duration.ofDays(RECONCILE_LOOKBACK_DAYS)))) {
            try {
                reconcile(reference);
                checked++;
            } catch (RuntimeException e) {
                LOGGER.warn("Could not reconcile a payment; it will be checked again on the next run.", e);
            }
        }
        return checked;
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EscrowResponse getEscrowForBrand(long brandId, long campaignId) {
        campaigns.requireOwnedByBrand(brandId, campaignId);
        return escrowOf(campaignId);
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EscrowResponse getEscrowForCreator(long creatorId, long campaignId) {
        campaigns.requireReceivedByCreator(creatorId, campaignId);
        return escrowOf(campaignId);
    }

    private EscrowResponse escrowOf(long campaignId) {
        EscrowPayment escrow = escrows.findByCampaignId(campaignId)
                .orElseThrow(() -> new PaymentNotFoundException("No payment has been started for this campaign."));
        return escrowMapper.toResponse(escrow, releases.findByEscrowId(escrow.getId()).orElse(null),
                payouts.available(), payouts.simulated());
    }

    private void notify(Long userId, CampaignPaymentState campaign, String type, String message) {
        notifications.save(new Notification(userId, campaign.id(), type, message));
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
