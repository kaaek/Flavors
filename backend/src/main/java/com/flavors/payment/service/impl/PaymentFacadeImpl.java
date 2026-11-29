package com.flavors.payment.service.impl;

import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentFacade;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Payment's published reads. The money commands are handled by {@link EscrowCommandServiceImpl}. */
@Service
public class PaymentFacadeImpl implements PaymentFacade {

    private final EscrowPaymentRepository escrows;
    private final EscrowReleaseOperationRepository releases;

    public PaymentFacadeImpl(EscrowPaymentRepository escrows, EscrowReleaseOperationRepository releases) {
        this.escrows = escrows;
        this.releases = releases;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<EscrowStatus> escrowStatus(long campaignId) {
        return escrows.findByCampaignId(campaignId).map(EscrowPayment::getStatus);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PayoutStatus> payoutStatus(long campaignId) {
        return escrows.findByCampaignId(campaignId)
                .flatMap(escrow -> releases.findByEscrowId(escrow.getId()))
                .map(EscrowReleaseOperation::getStatus);
    }
}
