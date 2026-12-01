package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.CampaignRepository.EscrowConsistencyFacts;
import com.flavors.entity.Notification;
import com.flavors.notification.api.NotificationWritePort;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.api.PaymentMonitoring.PaymentSnapshot;
import com.flavors.service.AuditLogger;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Reports contradictions between committed campaign and payment facts in the shared database. */
@Component
public class CampaignEscrowConsistencyJob {
    private static final Logger LOGGER = LoggerFactory.getLogger(CampaignEscrowConsistencyJob.class);
    private static final PageRequest BATCH = PageRequest.ofSize(500);

    private final CampaignJobLock jobLock;
    private final CampaignRepository campaigns;
    private final PaymentMonitoring payment;
    private final NotificationWritePort notifications;
    private final AuditLogger audit;
    private final TransactionTemplate batchTransaction;

    CampaignEscrowConsistencyJob(CampaignJobLock jobLock, CampaignRepository campaigns, PaymentMonitoring payment,
            NotificationWritePort notifications, AuditLogger audit, PlatformTransactionManager transactionManager) {
        this.jobLock = jobLock;
        this.campaigns = campaigns;
        this.payment = payment;
        this.notifications = notifications;
        this.audit = audit;
        this.batchTransaction = new TransactionTemplate(transactionManager);
        // Both projections must describe the same committed snapshot, even while sagas are progressing.
        batchTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Scheduled(cron = "${flavors.escrow.consistency-cron:0 0 3 * * *}",
            zone = "${flavors.escrow.consistency-zone:Asia/Beirut}")
    public void checkCampaignEscrows() {
        jobLock.run(CampaignJobLock.ESCROW_CONSISTENCY, () -> {
            long cursor = 0;
            while (true) {
                long afterId = cursor;
                cursor = batchTransaction.execute(tx -> checkBatch(afterId));
                if (cursor == afterId) {
                    return;
                }
            }
        });
    }

    private long checkBatch(long afterId) {
        var batch = campaigns.findEscrowConsistencyFacts(afterId, BATCH);
        var snapshots = payment.snapshots(batch.stream().map(EscrowConsistencyFacts::getId).toList());
        for (var campaign : batch) {
            var escrow = snapshots.get(campaign.getId());
            if (inconsistent(campaign, escrow)) {
                String status = escrow == null ? "MISSING" : escrow.escrowStatus().name();
                String outcome = campaign.getMoneyOutcome() == null ? "NONE" : campaign.getMoneyOutcome().name();
                LOGGER.error("ALERT: campaign {} is {} with money outcome {} and escrow {}", campaign.getId(),
                        campaign.getStatus(), outcome, status);
                audit.record(Notification.CAMPAIGN_ESCROW_INCONSISTENCY, "campaign", campaign.getId(),
                        Map.of("campaignStatus", campaign.getStatus().name(), "moneyOutcome", outcome,
                                "escrowStatus", status));
                notifications.alertAdmins(campaign.getId(), Notification.CAMPAIGN_ESCROW_INCONSISTENCY,
                        "Campaign " + campaign.getId() + " is " + campaign.getStatus() + " with money outcome "
                                + outcome + " and escrow " + status + ". Review the campaign and payment records.");
            }
        }
        return batch.isEmpty() ? afterId : batch.getLast().getId();
    }

    private static boolean inconsistent(EscrowConsistencyFacts campaign, PaymentSnapshot escrow) {
        EscrowStatus status = escrow == null ? null : escrow.escrowStatus();
        if (campaign.getStatus() == CampaignStatus.EXPIRED
                && (status == EscrowStatus.HELD || status == EscrowStatus.FROZEN || status == EscrowStatus.RELEASED)) {
            return true;
        }
        // Campaign records a final outcome only after payment commits it. Earlier statuses can lag in either direction.
        var outcome = campaign.getMoneyOutcome();
        if (outcome == null) {
            return false;
        }
        return switch (outcome) {
            case RELEASED -> status != EscrowStatus.RELEASED;
            case REFUNDED -> status != EscrowStatus.REFUNDED;
            case SPLIT -> (status != EscrowStatus.RELEASED && status != EscrowStatus.REFUNDED)
                    || escrow.settlement() == null || escrow.settlement().settledAt() == null
                    || escrow.settlement().creatorSharePercent() <= 0 || escrow.settlement().creatorSharePercent() >= 100;
        };
    }
}
