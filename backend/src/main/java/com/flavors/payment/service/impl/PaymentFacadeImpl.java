package com.flavors.payment.service.impl;

import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentFacade;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.entity.EscrowPayment;
import com.flavors.payment.entity.EscrowReleaseOperation;
import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.repository.EscrowReleaseOperationRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.payment.service.EscrowReleaseService;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Payment's published interface. The release commands delegate to {@link EscrowReleaseService} untouched, so each keeps
 * its own transaction rule (joins the review transaction, runs in a new one, or must already be inside one).
 */
@Service
public class PaymentFacadeImpl implements PaymentFacade {

    private final EscrowPaymentRepository escrows;
    private final EscrowReleaseOperationRepository releases;
    private final PaymentTransactionRepository transactions;
    private final EscrowReleaseService escrowReleases;

    public PaymentFacadeImpl(EscrowPaymentRepository escrows, EscrowReleaseOperationRepository releases,
                             PaymentTransactionRepository transactions, EscrowReleaseService escrowReleases) {
        this.escrows = escrows;
        this.releases = releases;
        this.transactions = transactions;
        this.escrowReleases = escrowReleases;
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

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean closePaymentWindow(long campaignId) {
        EscrowPayment escrow = escrows.findByCampaignId(campaignId).orElse(null);
        if (escrow != null && escrow.getStatus() != EscrowStatus.PENDING
                && !(escrow.getStatus() == EscrowStatus.REFUNDED && DemoPaymentProvider.NAME.equals(escrow.getProvider()))) {
            return false;
        }
        if (escrow != null) {
            // Unfinished attempts are closed, so a late answer for them is recorded as not held rather than reopening the campaign.
            for (PaymentTransaction open : transactions.findByEscrowIdAndTypeAndStatusOrderByIdDesc(
                    escrow.getId(), PaymentTransactionType.CHARGE, PaymentTransactionStatus.PENDING)) {
                open.fail();
            }
        }
        return true;
    }

    @Override
    public boolean authorizeApprovedRelease(long campaignId, long submissionId, long reviewId) {
        return escrowReleases.authorizeApproved(campaignId, submissionId, reviewId);
    }

    @Override
    public boolean authorizeOverdueRelease(long campaignId) {
        return escrowReleases.authorizeOverdue(campaignId);
    }

    @Override
    public boolean freezeEscrowForRejection(long campaignId, long submissionId, long reviewId) {
        return escrowReleases.freezeForRejection(campaignId, submissionId, reviewId);
    }

    @Override
    public int recoverApprovedReleases() {
        return escrowReleases.recoverApprovedReviews();
    }
}
