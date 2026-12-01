package com.flavors.payment.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public interface PaymentMonitoring {

    /** Escrow-backed campaign IDs, unique and descending. Null starts at the newest ID. */
    List<Long> campaignIdsBefore(Long beforeId, int limit);

    long escrowCount();

    long escrowCountForCampaigns(List<Long> campaignIds);

    Map<Long, PaymentSnapshot> snapshots(List<Long> campaignIds);

    Page<TransactionView> history(long escrowId, Pageable page);

    record PaymentSnapshot(
            long escrowId,
            EscrowStatus escrowStatus,
            long amountCents,
            String latestChargeStatus,
            boolean chargeSucceeded,
            PayoutStatus payoutStatus,
            boolean payoutRetryable,
            boolean needsReview,
            Long payoutAmountCents,
            long paidOutCents,
            RefundOperations refunds,
            long refundedCents,
            Settlement settlement
    ) {}

    /**
     * At most one operation per charge, so pending and confirmed refunds can coexist on one escrow. {@code attempts},
     * {@code lastErrorCode} and {@code authorizedAt} describe the pending operation that most needs attention (null when
     * none is pending); {@code needsAttention} is the stuck-refund rule of {@code StuckOperationAlert} (EEC-108).
     */
    record RefundOperations(long authorizedCount, long confirmedCount, long authorizedCents,
                            long confirmedCents, boolean retryPending, boolean needsAttention, Integer attempts,
                            String lastErrorCode, Instant authorizedAt) {}

    record Settlement(int creatorSharePercent, long creatorNetCents, long refundCents,
                      Instant decidedAt, Instant settledAt) {}

    record TransactionView(
            Long id,
            String type,
            String status,
            long amountCents,
            Instant createdAt
    ) {}
}
