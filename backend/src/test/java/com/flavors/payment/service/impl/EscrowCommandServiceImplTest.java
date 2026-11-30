package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.contracts.commands.v1.ClosePaymentWindowV1;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.PaymentCommandRejectedV1;
import com.flavors.contracts.events.v1.PaymentEscrowFrozenV1;
import com.flavors.contracts.events.v1.PaymentReleaseAuthorizedV1;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.payment.enums.ReleaseAuthorizationSource;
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
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * What payment does with each command (money-flow design section 2, conventions): it executes only what its own escrow
 * allows, drops a stale or repeated command, waits (never rejects) while the hold lags, and says so when it can never apply.
 * Design tests T12, T13 and T14 at unit level; the flow with the real consumers is in {@code ReleaseSagaIT} and
 * {@code EscrowFreezingIT}.
 */
class EscrowCommandServiceImplTest {

    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");
    private static final UUID ID = UUID.randomUUID();

    private final EscrowPaymentRepository escrows = mock(EscrowPaymentRepository.class);
    private final EscrowReleaseOperationRepository operations = mock(EscrowReleaseOperationRepository.class);
    private final PaymentTransactionRepository transactions = mock(PaymentTransactionRepository.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final EscrowRefundService refunds = mock(EscrowRefundService.class);
    private final EscrowCommandServiceImpl service = new EscrowCommandServiceImpl(escrows, operations, transactions, audit,
            outbox, refunds, mock(EscrowRefundOperationRepository.class), Clock.fixed(NOW, ZoneOffset.UTC));
    private EscrowPayment escrow;

    @BeforeEach
    void setUp() {
        escrow = escrow(EscrowStatus.HELD);
        when(operations.saveAndFlush(any())).thenAnswer(call -> {
            EscrowReleaseOperation saved = call.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 9L);
            return saved;
        });
    }

    private EscrowPayment escrow(EscrowStatus status) {
        EscrowPayment created = new EscrowPayment(42L, 2L, 20_000, "test", NOW.minusSeconds(60));
        ReflectionTestUtils.setField(created, "id", 5L);
        ReflectionTestUtils.setField(created, "status", status);
        when(escrows.findByCampaignIdForUpdate(42L)).thenReturn(Optional.of(created));
        when(escrows.findByCampaignId(42L)).thenReturn(Optional.of(created));
        return created;
    }

    private static AuthorizeReleaseV1 authorize(long version) {
        return new AuthorizeReleaseV1(42L, 7L, 8L, "APPROVAL", 20_000, NOW, version);
    }

    @Test
    void aHeldEscrowGetsOneReleaseOperationWithTheFeeSnapshotAndTheAuditAndEvent() {
        service.authorizeRelease(ID, authorize(3));

        var saved = org.mockito.ArgumentCaptor.forClass(EscrowReleaseOperation.class);
        verify(operations).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getAuthorizationSource()).isEqualTo(ReleaseAuthorizationSource.APPROVAL);
        assertThat(saved.getValue().getFeeCents()).isEqualTo(3_000);
        assertThat(saved.getValue().getCreatorNetCents()).isEqualTo(17_000);
        assertThat(escrow.getLastCampaignVersion()).isEqualTo(3);
        assertThat(escrow.getStatus()).isEqualTo(EscrowStatus.HELD); // nothing moves at authorization
        verify(audit).record(eq("ESCROW_RELEASE_AUTHORIZED"), eq("escrow_release_operation"), eq(9L), any());
        verify(outbox).write(eq(PaymentReleaseAuthorizedV1.TYPE), eq(1), eq("escrow_payment"), eq("5"), isNull(),
                any(PaymentReleaseAuthorizedV1.class));
    }

    @Test
    void aCommandThatIsNotNewerThanTheLastOneIsAcknowledgedAndDropped() {
        ReflectionTestUtils.setField(escrow, "lastCampaignVersion", 5L);

        service.authorizeRelease(ID, authorize(5));
        service.authorizeRelease(ID, authorize(2));
        service.freezeEscrow(ID, new FreezeEscrowV1(42L, "REJECTION", null, 8L, 4));

        verify(operations, never()).saveAndFlush(any());
        assertThat(escrow.getStatus()).isEqualTo(EscrowStatus.HELD);
        verify(audit, times(3)).record(eq("PAYMENT_COMMAND_STALE"), eq("escrow_payment"), eq(5L), any());
        verifyNoInteractions(outbox);
    }

    @Test
    void anIdenticalAuthorizationAgainIsAckedAndADifferentOneIsRejected() {
        EscrowReleaseOperation existing = new EscrowReleaseOperation(5L, 7L, 8L, ReleaseAuthorizationSource.APPROVAL,
                20_000, NOW);
        when(operations.findByEscrowId(5L)).thenReturn(Optional.of(existing));

        service.authorizeRelease(ID, authorize(3));
        verify(operations, never()).saveAndFlush(any());
        verifyNoInteractions(outbox);

        service.authorizeRelease(ID, new AuthorizeReleaseV1(42L, 99L, 8L, "APPROVAL", 20_000, NOW, 4));
        verify(outbox).write(eq(PaymentCommandRejectedV1.TYPE), eq(1), eq("campaign"), eq("42"), isNull(),
                any(PaymentCommandRejectedV1.class));
    }

    @Test
    void aPendingEscrowMakesTheCommandWaitAndItIsNotMarkedAsApplied() {
        escrow = escrow(EscrowStatus.PENDING);

        assertThatThrownBy(() -> service.authorizeRelease(ID, authorize(3))).isInstanceOf(RetryLaterException.class);
        assertThatThrownBy(() -> service.freezeEscrow(ID, new FreezeEscrowV1(42L, "REJECTION", null, 8L, 3)))
                .isInstanceOf(RetryLaterException.class);

        assertThat(escrow.getLastCampaignVersion()).isZero();
        verifyNoInteractions(outbox);
    }

    @ParameterizedTest
    @EnumSource(value = EscrowStatus.class, names = {"FROZEN", "RELEASED", "REFUNDED"})
    void anEscrowThatCannotBeReleasedRejectsTheCommandForGood(EscrowStatus status) {
        escrow = escrow(status);

        service.authorizeRelease(ID, authorize(3));

        verify(operations, never()).saveAndFlush(any());
        verify(outbox).write(eq(PaymentCommandRejectedV1.TYPE), eq(1), eq("campaign"), eq("42"), isNull(), any());
        assertThat(escrow.getLastCampaignVersion()).isEqualTo(3);
    }

    @Test
    void aWrongAmountIsRejectedAndMovesNothing() {
        service.authorizeRelease(ID, new AuthorizeReleaseV1(42L, 7L, 8L, "APPROVAL", 19_999, NOW, 3));

        verify(operations, never()).saveAndFlush(any());
        verify(outbox).write(eq(PaymentCommandRejectedV1.TYPE), eq(1), eq("campaign"), eq("42"), isNull(), any());
    }

    @Test
    void aHeldEscrowIsFrozenOnceAndAFrozenOneAcknowledgesTheRepeat() {
        service.freezeEscrow(ID, new FreezeEscrowV1(42L, "REJECTION", null, 8L, 3));

        assertThat(escrow.getStatus()).isEqualTo(EscrowStatus.FROZEN);
        verify(outbox).write(eq(PaymentEscrowFrozenV1.TYPE), eq(1), eq("escrow_payment"), eq("5"), isNull(),
                any(PaymentEscrowFrozenV1.class));

        service.freezeEscrow(UUID.randomUUID(), new FreezeEscrowV1(42L, "REJECTION", null, 8L, 4));
        verify(outbox, times(1)).write(eq(PaymentEscrowFrozenV1.TYPE), anyInt(), any(), any(), any(), any());
        verify(audit, times(1)).record(eq("ESCROW_FROZEN"), any(), anyLong(), any());
    }

    @Test
    void anEscrowWithAReleaseOperationIsNeverFrozen() {
        when(operations.findByEscrowId(5L)).thenReturn(Optional.of(mock(EscrowReleaseOperation.class)));

        service.freezeEscrow(ID, new FreezeEscrowV1(42L, "REJECTION", null, 8L, 3));

        assertThat(escrow.getStatus()).isEqualTo(EscrowStatus.HELD);
        verify(outbox).write(eq(PaymentCommandRejectedV1.TYPE), eq(1), eq("campaign"), eq("42"), isNull(), any());
    }

    @Test
    void closingThePaymentWindowFailsOnlyTheChargesCampaignHasNotAnswered() {
        escrow = escrow(EscrowStatus.PENDING);
        PaymentTransaction open = mock(PaymentTransaction.class);
        PaymentTransaction answered = mock(PaymentTransaction.class);
        when(answered.getActivationOutcome()).thenReturn("REFUSED");
        when(transactions.findByEscrowIdAndTypeAndStatusOrderByIdDesc(5L, PaymentTransactionType.CHARGE,
                PaymentTransactionStatus.PENDING)).thenReturn(List.of(open, answered));

        service.closePaymentWindow(ID, new ClosePaymentWindowV1(42L, "TIMER_B", 3));

        verify(open).fail();
        verify(answered, never()).fail();
        assertThat(escrow.getLastCampaignVersion()).isEqualTo(3);
    }

    @Test
    void closingTheWindowOverHeldMoneyOrWithoutAnEscrowDoesNothing() {
        service.closePaymentWindow(ID, new ClosePaymentWindowV1(42L, "TIMER_B", 3));
        verify(transactions, never()).findByEscrowIdAndTypeAndStatusOrderByIdDesc(anyLong(), any(), any());

        when(escrows.findByCampaignIdForUpdate(42L)).thenReturn(Optional.empty());
        service.closePaymentWindow(ID, new ClosePaymentWindowV1(42L, "TIMER_B", 4));
        verifyNoInteractions(outbox);
    }

    @Test
    void anUnsupportedRefundReasonIsAnsweredWithARejection() {
        RefundEscrowV1 command = new RefundEscrowV1(42L, "UNKNOWN", 20_000, null, 3);
        doThrow(new RefundRejectedException("UNSUPPORTED_REFUND_REASON")).when(refunds).refundEscrow(command);

        service.refundEscrow(ID, command);

        verify(outbox).write(eq(PaymentCommandRejectedV1.TYPE), eq(1), eq("campaign"), eq("42"), isNull(),
                eq(new PaymentCommandRejectedV1(42L, ID.toString(), RefundEscrowV1.TYPE, "UNSUPPORTED_REFUND_REASON")));
    }

    private static int anyInt() {
        return org.mockito.ArgumentMatchers.anyInt();
    }
}
