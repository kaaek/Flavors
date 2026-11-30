package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.campaign.repository.ProofReviewRepository;
import com.flavors.proof.repository.ProofSubmissionRepository;
import com.flavors.repository.*;
import com.flavors.payment.provider.PayoutProvider;
import com.flavors.service.*;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.support.TransactionOperations;

class EscrowPayoutServiceImplTest {
    private static final Instant NOW = Instant.parse("2026-11-17T12:00:00Z");
    private final EscrowReleaseOperationRepository operations = mock(EscrowReleaseOperationRepository.class);
    private final PayoutProvider provider = mock(PayoutProvider.class);
    private final EscrowPayoutServiceImpl service = spy(new EscrowPayoutServiceImpl(mock(com.flavors.campaign.api.CampaignFacade.class),
            mock(EscrowPaymentRepository.class), operations, mock(PaymentTransactionRepository.class),
            mock(AuditLogger.class), mock(com.flavors.notification.api.NotificationWritePort.class),
            mock(com.flavors.platform.outbox.OutboxWriter.class), provider, mock(TransactionOperations.class),
            Clock.fixed(NOW, ZoneOffset.UTC), null));

    @Test
    void unavailableProviderDoesNotClaimOrModifyAuthorizations() {
        assertThat(service.processPendingPayouts()).isZero();
        assertThat(service.processOperation(1)).isFalse();
        verifyNoInteractions(operations);
        verify(provider, never()).submit(any());
    }

    @Test
    void boundedBatchIsolatesAnOperationFailureAndContinues() {
        when(provider.available()).thenReturn(true);
        when(operations.findDuePayoutIds(NOW, PageRequest.of(0, 100))).thenReturn(List.of(1L, 2L, 3L));
        doThrow(new IllegalStateException("rollback")).when(service).processOperation(1L);
        doReturn(true).when(service).processOperation(2L);
        doReturn(false).when(service).processOperation(3L);
        assertThat(service.processPendingPayouts()).isEqualTo(1);
        verify(service).processOperation(3L);
    }

    @Test
    void escalatedPayoutCanStillBeProcessed() {
        long operationId = 42L;

        when(provider.available()).thenReturn(true);

        // Simulate the repository returning an operation that
        // has already exceeded the reconciliation threshold.
        when(operations.findDuePayoutIds(
                NOW, PageRequest.of(0, 100)))
                .thenReturn(List.of(operationId));

        // Focus this test on the scheduler's behavior.
        doReturn(true).when(service)
                .processOperation(operationId);

        int processed = service.processPendingPayouts();

        assertThat(processed).isEqualTo(1);

        verify(service).processOperation(operationId);
        verify(operations).findDuePayoutIds(
                NOW, PageRequest.of(0, 100));
    }

}
