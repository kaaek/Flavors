package com.flavors.payment.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface PaymentMonitoring {

    Map<Long, EscrowStatus> statuses();

    Optional<PaymentDetails> details(long campaignId);

    record PaymentDetails(
            EscrowStatus escrowStatus,
            long amountCents,
            List<TransactionView> history
    ) {}

    record TransactionView(
            Long id,
            String type,
            String status,
            long amountCents,
            Instant createdAt
    ) {}
}