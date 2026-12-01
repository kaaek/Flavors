package com.flavors.payment.entity;

import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;
import org.hibernate.annotations.CreationTimestamp;

/**
 * One money movement with the provider, failed attempts included (table {@code payment_transaction}, V5). For a
 * payment, {@link #providerRef} is the reference the provider knows the attempt by: it is unique, so the same
 * confirmation can match one row only (EX-F7.1.3).
 */
@Entity
public class PaymentTransaction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long escrowId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentTransactionType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentTransactionStatus status;

    @Column(nullable = false)
    private Long amountCents;

    @Column(unique = true, length = 100)
    private String providerRef;

    @Column(length = 200)
    private String idempotencyKey;

    /** Campaign's answer to "this charge was paid" (V15): {@code ACTIVATED} or {@code REFUSED}; null until asked. */
    @Column(length = 20)
    private String activationOutcome;

    @Column(length = 40)
    private String activationRefusedReason;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    /** For JPA only. */
    protected PaymentTransaction() {
    }

    public PaymentTransaction(Long escrowId, PaymentTransactionType type, long amountCents, String providerRef,
                              String idempotencyKey) {
        this.escrowId = escrowId;
        this.type = type;
        this.status = PaymentTransactionStatus.PENDING;
        this.amountCents = amountCents;
        this.providerRef = providerRef;
        this.idempotencyKey = idempotencyKey;
    }

    public void succeed() {
        this.status = PaymentTransactionStatus.SUCCEEDED;
    }

    public void fail() {
        this.status = PaymentTransactionStatus.FAILED;
    }

    public void retryPayout() {
        if (type != PaymentTransactionType.RELEASE || status != PaymentTransactionStatus.FAILED) {
            throw new IllegalStateException("Only a definitively failed release can retry.");
        }
        status = PaymentTransactionStatus.PENDING;
    }

    public void recordPayoutReference(String reference) {
        if (type != PaymentTransactionType.RELEASE || reference == null || reference.isBlank()
                || reference.length() > 100 || (providerRef != null && !providerRef.equals(reference))) {
            throw new IllegalStateException("Invalid or conflicting payout reference.");
        }
        providerRef = reference;
    }

    /** Written once, never re-asked: campaign's decision about this paid charge (money-flow design S1). */
    public void recordActivation(boolean activated, String refusedReason) {
        if (activationOutcome != null) {
            throw new IllegalStateException("The activation of charge " + id + " was already recorded.");
        }
        activationOutcome = activated ? "ACTIVATED" : "REFUSED";
        activationRefusedReason = activated ? null : refusedReason;
    }

    public String getActivationOutcome() {
        return activationOutcome;
    }

    public String getActivationRefusedReason() {
        return activationRefusedReason;
    }

    public Long getId() {
        return id;
    }

    public Long getEscrowId() {
        return escrowId;
    }

    public PaymentTransactionType getType() {
        return type;
    }

    public PaymentTransactionStatus getStatus() {
        return status;
    }

    public long getAmountCents() {
        return amountCents;
    }

    public String getProviderRef() {
        return providerRef;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
