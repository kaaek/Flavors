package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.flavors.campaign.service.ProofReviewService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

class EscrowReleaseDeadlineJobTest {
    private final ProofReviewService reviews = mock(ProofReviewService.class);
    private final EscrowReleaseProcessingServiceImpl processing = new EscrowReleaseProcessingServiceImpl(reviews);

    @Test
    void oneFailureDoesNotPreventLaterCandidatesAndNextRunRetries() {
        when(reviews.findOverdueCampaignIds()).thenReturn(List.of(1L, 2L, 3L));
        when(reviews.authorizeOverdue(1L)).thenThrow(new IllegalStateException("interrupted")) .thenReturn(true);
        when(reviews.authorizeOverdue(2L)).thenReturn(false);
        when(reviews.authorizeOverdue(3L)).thenReturn(true).thenReturn(false);
        assertThat(processing.authorizeOverdueBatch()).isEqualTo(1);
        assertThat(processing.authorizeOverdueBatch()).isEqualTo(1);
        verify(reviews, times(2)).authorizeOverdue(3L);
    }

    @Test
    void jobUsesTheBatchServiceAndConfiguredMinuteSchedule() throws Exception {
        var batch = mock(com.flavors.campaign.service.EscrowReleaseProcessingService.class);
        var jobLock = mock(CampaignJobLock.class);
        var job = new EscrowReleaseDeadlineJob(batch, jobLock);
        job.authorizeOverdueReleases();
        verify(jobLock).run(eq(CampaignJobLock.RELEASE_DEADLINE), any(Runnable.class));
        Scheduled schedule = EscrowReleaseDeadlineJob.class.getMethod("authorizeOverdueReleases")
                .getAnnotation(Scheduled.class);
        assertThat(schedule.cron()).isEqualTo("${flavors.escrow.release-deadline-cron:0 * * * * *}");
        assertThat(schedule.zone()).isEqualTo("${flavors.escrow.release-deadline-zone:Asia/Beirut}");
    }
}
