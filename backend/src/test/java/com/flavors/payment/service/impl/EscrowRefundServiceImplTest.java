package com.flavors.payment.service.impl;

import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.entity.EscrowDisputeSettlement;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowRefundOperation;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.payment.repository.EscrowDisputeSettlementRepository;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowRefundOperationRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.payment.service.RefundRejectedException;
import com.flavors.platform.messaging.RetryLaterException;
import com.flavors.service.AuditLogger;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class EscrowRefundServiceImplTest {

    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");

    private final EscrowPaymentRepository escrows =
            mock(EscrowPaymentRepository.class);

    private final EscrowReleaseOperationRepository releases =
            mock(EscrowReleaseOperationRepository.class);

    private final PaymentTransactionRepository transactions =
            mock(PaymentTransactionRepository.class);

    private final EscrowDisputeSettlementRepository settlements = mock(EscrowDisputeSettlementRepository.class);
    private final EscrowRefundOperationRepository refunds = mock(EscrowRefundOperationRepository.class);

    private final AuditLogger audit =
            mock(AuditLogger.class);

    private final EscrowRefundServiceImpl service = new EscrowRefundServiceImpl(escrows, releases, settlements,
            refunds, transactions, audit, Clock.fixed(NOW, ZoneOffset.UTC));

    private EscrowPayment escrow;

    @BeforeEach
    void setUp() {

        escrow = new EscrowPayment(
                42L, 2L, 20000L, "DEMO", NOW.minusSeconds(60));

        ReflectionTestUtils.setField(escrow, "id", 5L);

        escrow.hold(NOW.minusSeconds(30));

        when(escrows.findByCampaignIdForUpdate(42L))
                .thenReturn(Optional.of(escrow));

        when(releases.findByEscrowId(5L))
                .thenReturn(Optional.empty());
    }

    private RefundEscrowV1 command(long amount, long version) {
        return new RefundEscrowV1(
                42L,
                "REMOVED_BY_ADMIN",
                amount,
                null,
                version);
    }

    private void prepareConfirmedCharge() {

        PaymentTransaction charge = new PaymentTransaction(
                5L,
                PaymentTransactionType.CHARGE,
                20000L,
                "demo-charge-42",
                null);

        ReflectionTestUtils.setField(charge, "id", 7L);

        charge.succeed();
        charge.recordActivation(true, null);

        when(transactions
                .findByEscrowIdAndTypeAndStatusOrderByIdDesc(
                        5L,
                        PaymentTransactionType.CHARGE,
                        PaymentTransactionStatus.SUCCEEDED))
                .thenReturn(List.of(charge));

        when(refunds.save(any(EscrowRefundOperation.class))).thenAnswer(invocation -> {
            EscrowRefundOperation operation = invocation.getArgument(0);
            ReflectionTestUtils.setField(operation, "id", 8L);
            when(refunds.findByChargeTransactionId(7L)).thenReturn(Optional.of(operation));
            return operation;
        });
    }

    @Test
    void heldEscrowIsReservedWhileTheRefundIsAuthorized() {
        prepareConfirmedCharge();

        service.refundEscrow(command(20_000, 3));

        assertThat(escrow.getStatus()).isEqualTo(EscrowStatus.HELD);
        assertThat(escrow.getRefundedCents()).isZero();
        assertThat(escrow.getLastCampaignVersion()).isEqualTo(3);
        assertThat(refunds.findByChargeTransactionId(7L)).hasValueSatisfying(operation -> {
            assertThat(operation.getStatus()).isEqualTo("AUTHORIZED");
            assertThat(operation.getAmountCents()).isEqualTo(20_000);
            assertThat(operation.getOperationKey()).isEqualTo("escrow-refund:7");
            assertThat(operation.getReason()).isEqualTo("REMOVED_BY_ADMIN");
        });
        verify(transactions, never()).saveAndFlush(any());
        verify(audit).record(eq("ESCROW_REFUND_AUTHORIZED"), eq("escrow_payment"), eq(5L), anyMap());
    }

    @Test
    void duplicateAndStaleCommandsAuthorizeOnce() {
        prepareConfirmedCharge();

        service.refundEscrow(command(20_000, 3));
        service.refundEscrow(command(20_000, 2));
        service.refundEscrow(command(20_000, 3));
        service.refundEscrow(command(20_000, 4));

        verify(refunds).save(any(EscrowRefundOperation.class));
        verify(audit).record(eq("ESCROW_REFUND_AUTHORIZED"), eq("escrow_payment"), eq(5L), anyMap());
    }

    @Test
    void incorrectRefundAmountIsRejected() {

        assertThatThrownBy(() ->
                service.refundEscrow(command(10000L, 3L)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(escrow.getStatus())
                .isEqualTo(EscrowStatus.HELD);

        verifyNoInteractions(transactions, audit);
    }

    @Test
    void authorizedReleasePreventsRefund() {

        when(releases.findByEscrowId(5L))
                .thenReturn(Optional.of(
                        mock(EscrowReleaseOperation.class)));

        assertThatThrownBy(() ->
                service.refundEscrow(command(20000L, 3L)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(escrow.getStatus())
                .isEqualTo(EscrowStatus.HELD);

        verifyNoInteractions(transactions, audit);
    }

    @Test
    void pendingEscrowWaitsForHold() {

        ReflectionTestUtils.setField(
                escrow, "status", EscrowStatus.PENDING);

        assertThatThrownBy(() ->
                service.refundEscrow(command(20000L, 3L)))
                .isInstanceOf(RetryLaterException.class);

        assertThat(escrow.getLastCampaignVersion())
                .isZero();

        verifyNoInteractions(transactions, audit);
    }

    @Test
    void unknownReasonIsRejectedWithoutLockingTheEscrow() {
        assertThatThrownBy(() -> service.refundEscrow(new RefundEscrowV1(42L, "UNKNOWN", 20_000, null, 3)))
                .isInstanceOf(RefundRejectedException.class).hasMessage("UNSUPPORTED_REFUND_REASON");
        verifyNoInteractions(escrows, transactions, audit);
    }

    @Test
    void aFrozenEscrowIsReservedForTheDisputeBeforeSettlement() {
        escrow.freeze(NOW);
        assertDisputeReservation(EscrowStatus.FROZEN);
    }

    @Test
    void anExistingSettlementPreventsAGeneralRefund() {
        when(settlements.findByEscrowId(5L)).thenReturn(Optional.of(mock(EscrowDisputeSettlement.class)));
        assertDisputeReservation(EscrowStatus.HELD);
    }

    @Test
    void anExistingRefundOperationPreventsAGeneralRefund() {
        when(refunds.existsByEscrowIdAndReason(5L, EscrowRefundOperation.DISPUTE_REMAINDER)).thenReturn(true);
        assertDisputeReservation(EscrowStatus.HELD);
    }

    private void assertDisputeReservation(EscrowStatus expectedStatus) {
        escrow.acceptCampaignVersion(2L);

        assertThatThrownBy(() -> service.refundEscrow(command(20_000, 3)))
                .isInstanceOf(RefundRejectedException.class).hasMessage("ESCROW_RESERVED_FOR_DISPUTE");

        assertThat(escrow.getStatus()).isEqualTo(expectedStatus);
        assertThat(escrow.getLastCampaignVersion()).isEqualTo(2L);
        verifyNoInteractions(transactions, audit);
    }
}
