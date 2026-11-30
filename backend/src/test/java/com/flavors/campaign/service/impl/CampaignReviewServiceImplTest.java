
package com.flavors.campaign.service.impl;

import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Review;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.ReviewNotAllowedException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.ReviewRepository;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CampaignReviewServiceImplTest {

    private CampaignRepository campaigns;
    private ReviewRepository reviews;
    private CampaignReviewServiceImpl service;

    @BeforeEach
    void setUp() {
        campaigns = mock(CampaignRepository.class);
        reviews = mock(ReviewRepository.class);
        service = new CampaignReviewServiceImpl(campaigns, reviews);
    }

    @Test
    void completedCampaignCanBeReviewed() {
        Campaign campaign = mock(Campaign.class);
        when(campaign.isReviewEligible()).thenReturn(true);
        when(campaigns.findByIdAndBrandIdForUpdate(10L, 1L))
                .thenReturn(Optional.of(campaign));
        when(reviews.saveAndFlush(any(Review.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        Review result = service.submit(1L, 10L, (short) 4, "Great work");

        assertThat(result.getRating()).isEqualTo((short) 4);
        assertThat(result.getText()).isEqualTo("Great work");
        assertThat(result.getCampaignId()).isEqualTo(10L);

        verify(reviews).saveAndFlush(any(Review.class));
    }

    @Test
    void activeCampaignCannotBeReviewed() {
        Campaign campaign = mock(Campaign.class);
        when(campaign.isReviewEligible()).thenReturn(false);
        when(campaigns.findByIdAndBrandIdForUpdate(10L, 1L))
                .thenReturn(Optional.of(campaign));

        assertThatThrownBy(() ->
                service.submit(1L, 10L, (short) 4, "Good"))
                .isInstanceOf(ReviewNotAllowedException.class);

        verify(reviews, never()).saveAndFlush(any());
    }

    @Test
    void duplicateReviewIsRejected() {
        Campaign campaign = mock(Campaign.class);
        when(campaign.isReviewEligible()).thenReturn(true);
        when(campaigns.findByIdAndBrandIdForUpdate(10L, 1L))
                .thenReturn(Optional.of(campaign));
        when(reviews.existsByCampaignId(10L)).thenReturn(true);

        assertThatThrownBy(() ->
                service.submit(1L, 10L, (short) 5, "Excellent"))
                .isInstanceOf(ReviewNotAllowedException.class);

        verify(reviews, never()).saveAndFlush(any());
    }

    @Test
    void anotherBrandCannotReviewCampaign() {
        when(campaigns.findByIdAndBrandIdForUpdate(10L, 2L))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() ->
                service.submit(2L, 10L, (short) 5, "Excellent"))
                .isInstanceOf(CampaignNotFoundException.class);

        verifyNoInteractions(reviews);
    }

    @Test
    void ratingBelowOneIsRejected() {
        Campaign campaign = mock(Campaign.class);
        when(campaign.isReviewEligible()).thenReturn(true);
        when(campaigns.findByIdAndBrandIdForUpdate(10L, 1L))
                .thenReturn(Optional.of(campaign));

        assertThatThrownBy(() ->
                service.submit(1L, 10L, (short) 0, null))
                .isInstanceOf(ValidationFailedException.class);

        verify(reviews, never()).saveAndFlush(any());
    }

    @Test
    void ratingAboveFiveIsRejected() {
        Campaign campaign = mock(Campaign.class);
        when(campaign.isReviewEligible()).thenReturn(true);
        when(campaigns.findByIdAndBrandIdForUpdate(10L, 1L))
                .thenReturn(Optional.of(campaign));

        assertThatThrownBy(() ->
                service.submit(1L, 10L, (short) 6, null))
                .isInstanceOf(ValidationFailedException.class);

        verify(reviews, never()).saveAndFlush(any());
    }

    @Test
    void reviewTextCannotExceedLimit() {
        Campaign campaign = mock(Campaign.class);
        when(campaign.isReviewEligible()).thenReturn(true);
        when(campaigns.findByIdAndBrandIdForUpdate(10L, 1L))
                .thenReturn(Optional.of(campaign));

        assertThatThrownBy(() ->
                service.submit(1L, 10L, (short) 4, "A".repeat(1001)))
                .isInstanceOf(ValidationFailedException.class);

        verify(reviews, never()).saveAndFlush(any());
    }
    @ParameterizedTest
        @CsvSource(value = {
                "COMPLETED, RELEASED, true",
                "COMPLETED, SPLIT, true",
                "COMPLETED, REFUNDED, true",
                "COMPLETED, NULL, true",
                "CANCELLED, REFUNDED, true",
                "REMOVED, REFUNDED, true",
                "CANCELLED, NULL, false",
                "REMOVED, NULL, false",
                "DISPUTED, NULL, false",
                "ACTIVE, NULL, false",
                "AWAITING_PAYMENT, NULL, false",
                "DRAFT, NULL, false",
                "REJECTED, NULL, false",
                "DECLINED, NULL, false",
                "EXPIRED, NULL, false",
                "PROOF_SUBMITTED, NULL, false",
                "CORRECTIONS_REQUESTED, NULL, false"
        }, nullValues = "NULL")
        void reviewEligibilityFollowsCampaignOutcome(
                CampaignStatus status,
                Campaign.MoneyOutcome outcome,
                boolean eligible) {

        Campaign campaign = new Campaign(
                1L, "Test campaign", Instant.now());

        ReflectionTestUtils.setField(campaign, "id", 10L);
        ReflectionTestUtils.setField(campaign, "status", status);
        ReflectionTestUtils.setField(campaign, "moneyOutcome", outcome);

        when(campaigns.findByIdAndBrandIdForUpdate(10L, 1L))
                .thenReturn(Optional.of(campaign));

        assertThat(campaign.isReviewEligible())
                .isEqualTo(eligible);

        if (eligible) {
                when(reviews.saveAndFlush(any(Review.class)))
                        .thenAnswer(invocation ->
                                invocation.getArgument(0));

                Review result = service.submit(
                        1L, 10L, (short) 5, "Great work");

                assertThat(result.getCampaignId()).isEqualTo(10L);

                verify(reviews).saveAndFlush(any(Review.class));

        } else {
                assertThatThrownBy(() ->
                        service.submit(1L, 10L, (short) 5, "Great work"))
                        .isInstanceOf(ReviewNotAllowedException.class)
                        .hasMessage("Campaign is not eligible for review");

                verify(reviews, never()).saveAndFlush(any());
        }
        }
}
