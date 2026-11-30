package com.flavors.payment.service.impl;

import com.flavors.payment.config.ConditionalOnPaymentExecution;
import com.flavors.payment.service.EscrowSettlementService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the refunds that campaign's decisions authorized (today: the remainder of a decided dispute). Same cadence as payouts. */
@Component
@ConditionalOnPaymentExecution
public class EscrowRefundJob {

    private final EscrowSettlementService settlements;

    public EscrowRefundJob(EscrowSettlementService settlements) {
        this.settlements = settlements;
    }

    @Scheduled(cron = "${flavors.payout.processing-cron:0 * * * * *}",
            zone = "${flavors.payout.processing-zone:Asia/Beirut}")
    public void processRefunds() {
        settlements.processPendingRefunds();
    }
}
