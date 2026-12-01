package com.flavors.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PaymentFacadeImplTest {

    private final EscrowPaymentRepository escrows = mock(EscrowPaymentRepository.class);
    private final EscrowReleaseOperationRepository releases = mock(EscrowReleaseOperationRepository.class);
    private final PaymentFacadeImpl facade = new PaymentFacadeImpl(escrows, releases);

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
}
