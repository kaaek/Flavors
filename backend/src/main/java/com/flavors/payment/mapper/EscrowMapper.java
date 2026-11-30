package com.flavors.payment.mapper;

import com.flavors.payment.dto.EscrowResponse;
import com.flavors.payment.dto.EscrowResponse.MoneyOutcome;
import com.flavors.payment.dto.EscrowResponse.SettlementStatus;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.repository.EscrowReadSnapshot;
import org.springframework.stereotype.Component;

/** Public read model only: no provider references, destinations, leases, counters, or error details. */
@Component
public class EscrowMapper {
    public EscrowResponse toResponse(EscrowReadSnapshot snapshot, boolean payoutAvailable, boolean configuredSimulation) {
        var escrow = snapshot.escrow();
        var operation = snapshot.release();
        var refund = snapshot.refund();
        var settlement = snapshot.settlement();
        MoneyOutcome outcome = switch (escrow.getStatus()) {
            case RELEASED -> escrow.getRefundedCents() > 0 ? MoneyOutcome.SPLIT : MoneyOutcome.RELEASED;
            case REFUNDED -> MoneyOutcome.REFUNDED;
            default -> null;
        };
        boolean released = outcome == MoneyOutcome.RELEASED || outcome == MoneyOutcome.SPLIT;
        Long gross = null;
        Long fee = null;
        Long net = null;
        if (released) {
            gross = escrow.getFeeCents() + escrow.getCreatorNetCents();
            fee = escrow.getFeeCents();
            net = escrow.getCreatorNetCents();
        } else if (operation != null) {
            gross = operation.getOriginalAmountCents();
            fee = operation.getFeeCents();
            net = operation.getCreatorNetCents();
        }
        // The refund can confirm first while a split's payout is still pending. Finalized escrow already includes it.
        long refundedCents = escrow.getRefundedCents();
        if (refundedCents == 0 && refund != null && refund.isConfirmed()) {
            refundedCents = refund.getAmountCents();
        }
        Boolean simulated = operation == null ? null : operation.getPayoutProvider() == null
                ? configuredSimulation : "SIMULATED".equals(operation.getPayoutProvider());
        return new EscrowResponse(escrow.getCampaignId(), escrow.getStatus(), escrow.getAmountCents(),
                escrow.getHeldAt(), escrow.getReleasedAt(), escrow.getUpdatedAt(),
                fee, net,
                operation == null ? null : operation.getStatus(),
                operation == null ? null : operation.getAuthorizationSource(),
                operation == null ? null : operation.getAuthorizedAt(),
                operation == null ? null : operation.getSubmittedAt(),
                operation == null ? null : operation.getConfirmedAt(),
                simulated,
                payoutAvailable,
                operation != null && operation.getNeedsReviewAt() != null,
                gross, refundedCents, outcome, snapshot.chargeStatus(),
                refund == null ? null : refund.getStatus(),
                refund == null ? null : refund.getAmountCents(),
                refund != null && !refund.isConfirmed() && refund.getAttempts() > 0,
                settlement == null ? null : settlement.isSettled() ? SettlementStatus.SETTLED : SettlementStatus.PENDING,
                DemoPaymentProvider.NAME.equals(escrow.getProvider()));
    }
}
