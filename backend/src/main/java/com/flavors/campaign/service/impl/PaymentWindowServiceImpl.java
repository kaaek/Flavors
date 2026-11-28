package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.service.PaymentWindowService;
import com.flavors.entity.Notification;
import com.flavors.payment.api.PaymentFacade;
import com.flavors.repository.NotificationRepository;
import com.flavors.service.AuditLogger;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

@Service
public class PaymentWindowServiceImpl implements PaymentWindowService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentWindowServiceImpl.class);

    private final CampaignRepository campaigns;
    private final PaymentFacade payments;
    private final NotificationRepository notifications;
    private final AuditLogger auditLogger;
    private final TransactionOperations tx;
    private final Clock clock;

    @Autowired
    public PaymentWindowServiceImpl(CampaignRepository campaigns, PaymentFacade payments,
                                    NotificationRepository notifications, AuditLogger auditLogger,
                                    TransactionOperations tx) {
        this(campaigns, payments, notifications, auditLogger, tx, Clock.systemUTC());
    }

    PaymentWindowServiceImpl(CampaignRepository campaigns, PaymentFacade payments,
                             NotificationRepository notifications, AuditLogger auditLogger,
                             TransactionOperations tx, Clock clock) {
        this.campaigns = campaigns;
        this.payments = payments;
        this.notifications = notifications;
        this.auditLogger = auditLogger;
        this.tx = tx;
        this.clock = clock;
    }

    /** Timer B. Each campaign is expired in its own transaction, so one failure cannot undo the others. */
    @Override
    public int expireOverduePayments() {
        Instant now = clock.instant();
        int expired = 0;
        for (Long campaignId : campaigns.findOverduePaymentIds(CampaignStatus.AWAITING_PAYMENT, now)) {
            try {
                if (Boolean.TRUE.equals(tx.execute(s -> expireOnePayment(campaignId, now)))) {
                    expired++;
                }
            } catch (RuntimeException e) {
                LOGGER.warn("Could not expire the payment window of campaign {}; it will be tried again on the next run.",
                        campaignId, e);
            }
        }
        return expired;
    }

    private boolean expireOnePayment(Long campaignId, Instant now) {
        Campaign campaign = campaigns.findByIdForUpdate(campaignId).orElse(null);
        if (campaign == null || campaign.getStatus() != CampaignStatus.AWAITING_PAYMENT
                || campaign.getPaymentDeadline() == null || campaign.getPaymentDeadline().isAfter(now)) {
            return false;
        }
        // Payment closes its unfinished attempts, unless money is already held or on its way out: then nothing expires.
        if (!payments.closePaymentWindow(campaignId)) {
            return false;
        }
        campaign.expirePayment(now);
        auditLogger.record("PAYMENT_WINDOW_EXPIRED", "campaign", campaignId);

        String message = "Campaign " + campaign.getName()
                + " expired: the payment was not made within 3 days. Nothing was charged.";
        notify(campaign.getBrandId(), campaign, Notification.CAMPAIGN_PAYMENT_EXPIRED, message);
        notify(campaign.getCreatorId(), campaign, Notification.CAMPAIGN_PAYMENT_EXPIRED, message);
        return true;
    }

    private void notify(Long userId, Campaign campaign, String type, String message) {
        notifications.save(new Notification(userId, campaign.getId(), type, message));
    }
}
