package com.flavors.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;
import java.util.Objects;
import org.hibernate.annotations.CreationTimestamp;

/**
 * Money going back to the brand (money-flow design section 1.3). Each charge has at most one refund operation.
 */
@Entity
public class EscrowRefundOperation {

    public static final String AUTHORIZED = "AUTHORIZED";
    public static final String CONFIRMED = "CONFIRMED";
    public static final String DISPUTE_REMAINDER = "DISPUTE_REMAINDER";
    public static final String NOT_HELD_RETURN = "NOT_HELD_RETURN";
    /** The provider cannot refund at all (Whish is collection-only, design Q2): retrying cannot help. */
    public static final String PROVIDER_UNSUPPORTED = "REFUND_PROVIDER_UNSUPPORTED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false)
    private Long escrowId;

    @Column(nullable = false, updatable = false, unique = true)
    private Long chargeTransactionId;

    @Column(nullable = false, updatable = false, length = 30)
    private String reason;

    @Column(updatable = false)
    private Long disputeId;

    @Column(nullable = false, updatable = false)
    private long amountCents;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency = "USD";

    @Column(nullable = false, updatable = false, unique = true, length = 100)
    private String operationKey;

    @Column(updatable = false, length = 100)
    private String correlationId;

    @Column(nullable = false, length = 20)
    private String status = AUTHORIZED;

    @Column(length = 100)
    private String providerRef;

    private Long paymentTransactionId;

    @Column(nullable = false, updatable = false)
    private Instant authorizedAt;

    private Instant confirmedAt;

    @Column(nullable = false)
    private int attempts;

    @Column(length = 100)
    private String lastErrorCode;

    private Instant nextAttemptAt;

    private Instant stuckAlertedAt;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    /** For JPA only. */
    protected EscrowRefundOperation() {
    }

    /** The part of a decided dispute that goes back to the brand: {@code amountCents} of the activated charge. */
    public static EscrowRefundOperation disputeRemainder(long escrowId, long chargeTransactionId, long disputeId,
                                                         long amountCents, Instant now, String correlationId) {
        return authorize(escrowId, chargeTransactionId, DISPUTE_REMAINDER, disputeId, amountCents, now, correlationId);
    }

    public static EscrowRefundOperation returnCharge(long escrowId, long chargeTransactionId, String reason,
                                                      long amountCents, Instant now, String correlationId) {
        return authorize(escrowId, chargeTransactionId, reason, null, amountCents, now, correlationId);
    }

    private static EscrowRefundOperation authorize(long escrowId, long chargeTransactionId, String reason,
                                                    Long disputeId, long amountCents, Instant now, String correlationId) {
        if (escrowId <= 0 || chargeTransactionId <= 0 || (disputeId != null && disputeId <= 0) || amountCents <= 0) {
            throw new IllegalArgumentException("Refund identifiers and amount must be positive.");
        }
        EscrowRefundOperation operation = new EscrowRefundOperation();
        operation.escrowId = escrowId;
        operation.chargeTransactionId = chargeTransactionId;
        operation.reason = Objects.requireNonNull(reason);
        operation.disputeId = disputeId;
        operation.amountCents = amountCents;
        operation.operationKey = "escrow-refund:" + chargeTransactionId;
        operation.correlationId = correlationId;
        operation.authorizedAt = Objects.requireNonNull(now, "now");
        operation.updatedAt = now;
        return operation;
    }

    /** The provider returned the money: this is the authoritative confirmation. Repeating it is harmless. */
    public void confirm(String reference, long paymentTransactionId, Instant now) {
        if (CONFIRMED.equals(status)) {
            if (!Objects.equals(providerRef, reference)) {
                throw new IllegalStateException("Conflicting refund reference.");
            }
            return;
        }
        if (reference == null || reference.isBlank() || reference.length() > 100) {
            throw new IllegalArgumentException("A refund confirmation needs the provider's reference.");
        }
        providerRef = reference;
        this.paymentTransactionId = paymentTransactionId;
        confirmedAt = Objects.requireNonNull(now);
        status = CONFIRMED;
        lastErrorCode = null;
        nextAttemptAt = null;
        updatedAt = now;
    }

    /** The provider could not return the money now; it stays AUTHORIZED and is asked again later. */
    public void recordAttemptFailed(String errorCode, Instant nextAttempt, Instant now) {
        if (CONFIRMED.equals(status)) {
            throw new IllegalStateException("A confirmed refund has no attempts left.");
        }
        attempts = Math.incrementExact(attempts);
        lastErrorCode = errorCode;
        nextAttemptAt = nextAttempt;
        updatedAt = Objects.requireNonNull(now);
    }

    /** A "stuck refund" alert was logged now (StuckOperationAlert); the next one waits a day. */
    public void markStuckAlerted(Instant now) {
        stuckAlertedAt = Objects.requireNonNull(now);
    }

    public boolean isConfirmed() {
        return CONFIRMED.equals(status);
    }

    public Long getId() {
        return id;
    }

    public Long getEscrowId() {
        return escrowId;
    }

    public Long getChargeTransactionId() {
        return chargeTransactionId;
    }

    public String getReason() {
        return reason;
    }

    public Long getDisputeId() {
        return disputeId;
    }

    public long getAmountCents() {
        return amountCents;
    }

    public String getOperationKey() {
        return operationKey;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public String getStatus() {
        return status;
    }

    public String getProviderRef() {
        return providerRef;
    }

    public Long getPaymentTransactionId() {
        return paymentTransactionId;
    }

    public Instant getConfirmedAt() {
        return confirmedAt;
    }

    public int getAttempts() {
        return attempts;
    }

    public String getLastErrorCode() {
        return lastErrorCode;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public Instant getStuckAlertedAt() {
        return stuckAlertedAt;
    }
}
