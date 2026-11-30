
package com.flavors.payment.service.impl;

import com.flavors.dto.CurrentUser;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.enums.Role;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.service.AuditLogger;
import com.flavors.payment.provider.PayoutProvider;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionOperations;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EscrowPayoutManualReviewTest {

    private final EscrowPaymentRepository escrows = mock(EscrowPaymentRepository.class);
    private final EscrowReleaseOperationRepository operations =
            mock(EscrowReleaseOperationRepository.class);
    private final AuditLogger audit = mock(AuditLogger.class);

    private final EscrowPayoutServiceImpl service =
            new EscrowPayoutServiceImpl(
                    mock(com.flavors.campaign.api.CampaignFacade.class),
                    escrows,
                    operations,
                    mock(PaymentTransactionRepository.class),
                    audit,
                    mock(com.flavors.notification.api.NotificationWritePort.class),
                    mock(com.flavors.platform.outbox.OutboxWriter.class),
                    mock(PayoutProvider.class),
                    mock(TransactionOperations.class),
                    java.time.Clock.systemUTC(),
                    null
            );

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private void authenticate(Role role) {
        CurrentUser user = new CurrentUser(
                7L, "reviewer@example.com", role, "unused", true);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        user, null, user.getAuthorities()));
    }

    private void eligiblePayout() {
        EscrowReleaseOperation operation = mock(EscrowReleaseOperation.class);
        EscrowPayment escrow = mock(EscrowPayment.class);

        when(operation.getId()).thenReturn(42L);
        when(operation.getEscrowId()).thenReturn(10L);
        when(operation.getNeedsReviewAt())
                .thenReturn(Instant.parse("2026-11-20T00:00:00Z"));
        when(operation.getStatus()).thenReturn(PayoutStatus.UNKNOWN);

        when(escrow.getId()).thenReturn(10L);
        when(escrow.getCampaignId()).thenReturn(20L);
        when(escrow.getStatus()).thenReturn(EscrowStatus.HELD);

        when(operations.findById(42L)).thenReturn(Optional.of(operation));
        when(escrows.findById(10L)).thenReturn(Optional.of(escrow));
        when(escrows.findByIdForUpdate(10L)).thenReturn(Optional.of(escrow));
        when(operations.findByEscrowIdForUpdate(10L))
                .thenReturn(Optional.of(operation));
    }

    @Test
    void administratorCanRecordEvidence() {
        authenticate(Role.ADMIN);
        eligiblePayout();

        service.recordManualReviewEvidence(
                42L, "provider-case-123", "Provider investigation recorded");

        verify(audit).record(
                eq("PAYOUT_MANUAL_REVIEW_EVIDENCE"),
                eq("escrow_release_operation"),
                eq(42L),
                eq(Map.of(
                        "campaignId", 20L,
                        "operationId", 42L,
                        "escrowId", 10L,
                        "evidenceReference", "provider-case-123",
                        "finding", "Provider investigation recorded"
                ))
        );
    }

    @Test
    void aDisputesShareWaitsOnAFrozenEscrowAndStillGetsItsEvidenceRecorded() {
        authenticate(Role.ADMIN);
        eligiblePayout();
        EscrowReleaseOperation operation = operations.findById(42L).orElseThrow();
        EscrowPayment escrow = escrows.findById(10L).orElseThrow();
        when(escrow.getStatus()).thenReturn(EscrowStatus.FROZEN);
        when(operation.getAuthorizationSource())
                .thenReturn(com.flavors.payment.enums.ReleaseAuthorizationSource.DISPUTE_DECISION);

        service.recordManualReviewEvidence(42L, "provider-case-9", "The transfer is stuck at the provider");

        verify(audit).record(eq("PAYOUT_MANUAL_REVIEW_EVIDENCE"), eq("escrow_release_operation"), eq(42L), any());
    }

    @Test
    void aFullReleaseOnAFrozenEscrowIsStillNotEligible() {
        authenticate(Role.ADMIN);
        eligiblePayout();
        EscrowReleaseOperation operation = operations.findById(42L).orElseThrow();
        EscrowPayment escrow = escrows.findById(10L).orElseThrow();
        when(escrow.getStatus()).thenReturn(EscrowStatus.FROZEN);
        when(operation.getAuthorizationSource())
                .thenReturn(com.flavors.payment.enums.ReleaseAuthorizationSource.APPROVAL);

        assertThatThrownBy(() -> service.recordManualReviewEvidence(42L, "ref", "finding"))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(audit);
    }

    @Test
    void brandCannotRecordEvidence() {
        authenticate(Role.BRAND);

        assertThatThrownBy(() -> service.recordManualReviewEvidence(
                42L, "provider-case-123", "Investigation recorded"))
                .isInstanceOf(
                        org.springframework.security.access.AccessDeniedException.class);

        verifyNoInteractions(audit);
    }

    @Test
    void blankEvidenceIsRejected() {
        authenticate(Role.ADMIN);

        assertThatThrownBy(() -> service.recordManualReviewEvidence(
                42L, " ", "Investigation recorded"))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(audit);
    }

    @Test
    void payoutNotFlaggedForReviewIsRejected() {
        authenticate(Role.ADMIN);
        eligiblePayout();

        EscrowReleaseOperation operation =
                operations.findById(42L).orElseThrow();

        when(operation.getNeedsReviewAt()).thenReturn(null);

        assertThatThrownBy(() -> service.recordManualReviewEvidence(
                42L, "provider-case-123", "Investigation recorded"))
                .isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(audit);
    }
}
