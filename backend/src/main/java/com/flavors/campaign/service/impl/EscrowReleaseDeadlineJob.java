package com.flavors.campaign.service.impl;

import com.flavors.campaign.service.EscrowReleaseProcessingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Timer C authorizes only. Payment owns payout execution. */
@Component
public class EscrowReleaseDeadlineJob {
    private static final Logger LOGGER = LoggerFactory.getLogger(EscrowReleaseDeadlineJob.class);
    private final EscrowReleaseProcessingService processing;
    private final CampaignJobLock jobLock;

    public EscrowReleaseDeadlineJob(EscrowReleaseProcessingService processing, CampaignJobLock jobLock) {
        this.processing = processing;
        this.jobLock = jobLock;
    }

    @Scheduled(cron = "${flavors.escrow.release-deadline-cron:0 * * * * *}",
            zone = "${flavors.escrow.release-deadline-zone:Asia/Beirut}")
    public void authorizeOverdueReleases() {
        jobLock.run(CampaignJobLock.RELEASE_DEADLINE, () -> {
            int authorized = processing.authorizeOverdueBatch();
            if (authorized > 0) {
                LOGGER.info("Timer C authorization completed: {} releases authorized.", authorized);
            }
        });
    }
}
