package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.payment.service.EscrowReleaseService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PaymentFacadeImplTest {

    private final EscrowPaymentRepository escrows = mock(EscrowPaymentRepository.class);
    private final EscrowReleaseOperationRepository releases = mock(EscrowReleaseOperationRepository.class);
    private final PaymentTransactionRepository transactions = mock(PaymentTransactionRepository.class);
    private final EscrowReleaseService escrowReleases = mock(EscrowReleaseService.class);
    private final PaymentFacadeImpl facade = new PaymentFacadeImpl(escrows, releases, transactions, escrowReleases);

    private EscrowPayment escrow(EscrowStatus status) {
        EscrowPayment escrow = mock(EscrowPayment.class);
        when(escrow.getId()).thenReturn(5L);
        when(escrow.getStatus()).thenReturn(status);
        when(escrows.findByCampaignId(42L)).thenReturn(Optional.of(escrow));
        return escrow;
    }

    @Test
    void noEscrowYetMeansNoStatusAndNoPayout() {
        when(escrows.findByCampaignId(42L)).thenReturn(Optional.empty());

        assertThat(facade.escrowStatus(42L)).isEmpty();
        assertThat(facade.payoutStatus(42L)).isEmpty();
    }

    @Test
    void theEscrowAndPayoutStatusesComeFromTheirRows() {
        escrow(EscrowStatus.HELD);
        EscrowReleaseOperation operation = mock(EscrowReleaseOperation.class);
        when(operation.getStatus()).thenReturn(PayoutStatus.AUTHORIZED);
        when(releases.findByEscrowId(5L)).thenReturn(Optional.of(operation));

        assertThat(facade.escrowStatus(42L)).contains(EscrowStatus.HELD);
        assertThat(facade.payoutStatus(42L)).contains(PayoutStatus.AUTHORIZED);
    }

    @Test
    void theWindowClosesWithoutAnEscrow() {
        when(escrows.findByCampaignId(42L)).thenReturn(Optional.empty());

        assertThat(facade.closePaymentWindow(42L)).isTrue();
    }

    @Test
    void theWindowClosesAPendingEscrowByFailingItsOpenCharges() {
        escrow(EscrowStatus.PENDING);
        PaymentTransaction open = mock(PaymentTransaction.class);
        when(transactions.findByEscrowIdAndTypeAndStatusOrderByIdDesc(
                5L, PaymentTransactionType.CHARGE, PaymentTransactionStatus.PENDING)).thenReturn(List.of(open));

        assertThat(facade.closePaymentWindow(42L)).isTrue();

        verify(open).fail();
    }

    @Test
    void aWindowCannotCloseOverMoneyThatIsHeld() {
        escrow(EscrowStatus.HELD);

        assertThat(facade.closePaymentWindow(42L)).isFalse();

        verify(transactions, never()).findByEscrowIdAndTypeAndStatusOrderByIdDesc(
                5L, PaymentTransactionType.CHARGE, PaymentTransactionStatus.PENDING);
    }

    @Test
    void theReleaseCommandsReachTheEscrowReleaseService() {
        when(escrowReleases.authorizeApproved(42L, 1L, 2L)).thenReturn(true);
        when(escrowReleases.authorizeOverdue(42L)).thenReturn(true);
        when(escrowReleases.freezeForRejection(42L, 1L, 3L)).thenReturn(true);
        when(escrowReleases.recoverApprovedReviews()).thenReturn(4);

        assertThat(facade.authorizeApprovedRelease(42L, 1L, 2L)).isTrue();
        assertThat(facade.authorizeOverdueRelease(42L)).isTrue();
        assertThat(facade.freezeEscrowForRejection(42L, 1L, 3L)).isTrue();
        assertThat(facade.recoverApprovedReleases()).isEqualTo(4);
    }
}
