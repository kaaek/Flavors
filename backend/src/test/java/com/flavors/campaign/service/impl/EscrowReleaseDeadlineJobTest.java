package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.flavors.payment.api.PaymentFacade;
import com.flavors.campaign.service.ProofReviewService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

class EscrowReleaseDeadlineJobTest {
    private final ProofReviewService reviews = mock(ProofReviewService.class);
    private final PaymentFacade releases = mock(PaymentFacade.class);
    private final EscrowReleaseProcessingServiceImpl processing = new EscrowReleaseProcessingServiceImpl(reviews, releases);

    @Test
    void oneFailureDoesNotPreventLaterCandidatesAndNextRunRetries() {
        when(reviews.findOverdueCampaignIds()).thenReturn(List.of(1L, 2L, 3L));
        when(releases.authorizeOverdueRelease(1L)).thenThrow(new IllegalStateException("interrupted")) .thenReturn(true);
        when(releases.authorizeOverdueRelease(2L)).thenReturn(false);
        when(releases.authorizeOverdueRelease(3L)).thenReturn(true).thenReturn(false);
        assertThat(processing.authorizeOverdueBatch()).isEqualTo(1);
        assertThat(processing.authorizeOverdueBatch()).isEqualTo(1);
        verify(releases, times(2)).authorizeOverdueRelease(3L);
    }

    @Test
    void jobUsesTheBatchServiceAndConfiguredMinuteSchedule() throws Exception {
        var batch = mock(com.flavors.campaign.service.EscrowReleaseProcessingService.class);
        var job = new EscrowReleaseDeadlineJob(batch);
        job.authorizeOverdueReleases();
        verify(batch).authorizeOverdueBatch();
        Scheduled schedule = EscrowReleaseDeadlineJob.class.getMethod("authorizeOverdueReleases")
                .getAnnotation(Scheduled.class);
        assertThat(schedule.cron()).isEqualTo("${flavors.escrow.release-deadline-cron:0 * * * * *}");
        assertThat(schedule.zone()).isEqualTo("${flavors.escrow.release-deadline-zone:Asia/Beirut}");
    }
}
