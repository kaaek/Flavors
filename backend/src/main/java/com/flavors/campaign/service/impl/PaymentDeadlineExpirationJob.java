package com.flavors.campaign.service.impl;

import com.flavors.campaign.service.PaymentWindowService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Timer B (FR-F7.6): expires accepted campaigns the brand did not pay for within 3 days. Same schedule style as Timer A. */
@Component
public class PaymentDeadlineExpirationJob {

    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentDeadlineExpirationJob.class);

    private final PaymentWindowService paymentWindows;
    private final CampaignJobLock jobLock;

    public PaymentDeadlineExpirationJob(PaymentWindowService paymentWindows, CampaignJobLock jobLock) {
        this.paymentWindows = paymentWindows;
        this.jobLock = jobLock;
    }

    @Scheduled(
            cron = "${flavors.payment.deadline-expiration-cron:0 * * * * *}",
            zone = "${flavors.payment.deadline-expiration-zone:Asia/Beirut}")
    public void expireOverduePayments() {
        jobLock.run(CampaignJobLock.PAYMENT_DEADLINE, () -> {
            int expired = paymentWindows.expireOverduePayments();
            if (expired > 0) {
                LOGGER.info("Payment deadline expiration completed: {} campaigns expired.", expired);
            }
        });
    }
}
