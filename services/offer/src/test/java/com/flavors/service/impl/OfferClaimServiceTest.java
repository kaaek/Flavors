package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.dto.ClaimRequest;
import com.flavors.dto.ClaimResponse;
import com.flavors.entity.Offer;
import com.flavors.entity.OfferCampaignStatus;
import com.flavors.entity.OfferClaim;
import com.flavors.mapper.OfferMapper;
import com.flavors.platform.web.ProblemException;
import com.flavors.repository.OfferCampaignStatusRepository;
import com.flavors.repository.OfferClaimRepository;
import com.flavors.repository.OfferRepository;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OfferClaimServiceTest {
    private static final Instant NOW = Instant.parse("2030-02-01T10:00:00Z");
    private static final String PHONE = "+12025550123";
    private static final String TOKEN = "a".repeat(43);
    private final OfferRepository offers = mock(OfferRepository.class);
    private final OfferClaimRepository claims = mock(OfferClaimRepository.class);
    private final OfferCampaignStatusRepository campaignStatuses = mock(OfferCampaignStatusRepository.class);
    private final OfferMapper mapper = mock(OfferMapper.class);
    private final ClaimPhonePrivacy privacy = new ClaimPhonePrivacy(testKey(1), testKey(2));
    private final OfferCampaignStatus campaign = mock(OfferCampaignStatus.class);
    private final Offer offer = mock(Offer.class);
    private final OfferClaimService service = new OfferClaimService(claims, offers, campaignStatuses, mapper,
            privacy, Clock.fixed(NOW, ZoneOffset.UTC), "Asia/Beirut");

    @BeforeEach
    void liveOffer() {
        when(offers.findCampaignId(1L)).thenReturn(Optional.of(2L));
        when(campaignStatuses.findByIdForUpdate(2L)).thenReturn(Optional.of(campaign));
        when(campaignStatuses.findById(2L)).thenReturn(Optional.of(campaign));
        when(campaign.getStatus()).thenReturn(CampaignStatus.ACTIVE);
        when(campaign.getCreatorId()).thenReturn(3L);
        when(campaign.getBrandId()).thenReturn(4L);
        when(campaignStatuses.isPublicCreator(3L)).thenReturn(true);
        when(offers.findById(1L)).thenReturn(Optional.of(offer));
        when(offer.getId()).thenReturn(1L);
        when(offer.getCampaignId()).thenReturn(2L);
        when(offer.getExpiresAt()).thenReturn(NOW.plusSeconds(3600));
        when(offer.getMaxRedemptions()).thenReturn(null);
        when(offer.getValidDays()).thenReturn(Offer.EVERY_DAY);
        when(offer.getPerPersonLimit()).thenReturn((short) 1);
    }

    @Test
    void aNewClaimReturnsAnOpaqueToken() {
        when(claims.save(any())).thenAnswer(call -> call.getArgument(0));
        var response = service.claim(1L, new ClaimRequest("+1 (202) 555-0123", true));
        var stored = ArgumentCaptor.forClass(OfferClaim.class);
        verify(claims).save(stored.capture());
        assertThat(response.qrToken()).matches("[A-Za-z0-9_-]{43}").isEqualTo(stored.getValue().getQrToken());
        assertThat(response.status()).isEqualTo(ClaimResponse.Status.UNUSED);
        verify(mapper).toStorefront(offer, 4L, ZoneId.of("Asia/Beirut"));
    }

    @Test
    void invalidPhoneOrMissingConsentDoesNotReadOrWriteClaims() {
        assertThatThrownBy(() -> service.claim(1L, new ClaimRequest(PHONE, false)))
                .isInstanceOf(ProblemException.class).hasMessageContaining("consent");
        assertThatThrownBy(() -> service.claim(1L, new ClaimRequest("+1-202-abc", true)))
                .isInstanceOf(ProblemException.class).hasMessageContaining("valid phone");
        verifyNoInteractions(claims);
    }

    @Test
    void returnsTheUnusedClaimForTheSameNormalizedPhone() {
        var existing = new OfferClaim(1L, new byte[0], privacy.hash(1L, PHONE), TOKEN, NOW);
        when(claims.findByOfferIdAndPhoneHashAndStatus(1L, privacy.hash(1L, PHONE), OfferClaim.Status.UNUSED))
                .thenReturn(Optional.of(existing));
        assertThat(service.claim(1L, new ClaimRequest("+1 (202) 555-0123", true)).qrToken()).isEqualTo(TOKEN);
        verify(claims, never()).save(any());
    }

    @Test
    void offersAtExpiryOrAtCapacityCannotBeClaimed() {
        when(offer.getExpiresAt()).thenReturn(NOW);
        assertThatThrownBy(() -> service.claim(1L, new ClaimRequest(PHONE, true)))
                .isInstanceOf(ProblemException.class).hasMessageContaining("expired");
        when(offer.getExpiresAt()).thenReturn(NOW.plusSeconds(3600));
        when(offer.getMaxRedemptions()).thenReturn(2);
        when(offers.countRedemptions(1L)).thenReturn(2L);
        assertThatThrownBy(() -> service.claim(1L, new ClaimRequest(PHONE, true)))
                .isInstanceOf(ProblemException.class).hasMessageContaining("redemption limit");
        verifyNoInteractions(claims);
    }

    @Test
    void redemptionLimitCountsRedeemedClaimsAndAllowsMoreWhenConfigured() {
        when(claims.countByOfferIdAndPhoneHashAndStatus(1L, privacy.hash(1L, PHONE), OfferClaim.Status.REDEEMED))
                .thenReturn(1L);
        assertThatThrownBy(() -> service.claim(1L, new ClaimRequest(PHONE, true)))
                .isInstanceOf(ProblemException.class).hasMessageContaining("per-person limit");
        when(offer.getPerPersonLimit()).thenReturn((short) 2);
        when(claims.save(any())).thenAnswer(call -> call.getArgument(0));
        assertThat(service.claim(1L, new ClaimRequest(PHONE, true)).qrToken()).isNotBlank();
    }

    @Test
    void invalidCampaignOrStorefrontCannotIssueCodes() {
        when(campaign.getStatus()).thenReturn(CampaignStatus.CORRECTIONS_REQUESTED);
        assertThatThrownBy(() -> service.claim(1L, new ClaimRequest(PHONE, true)))
                .isInstanceOf(ProblemException.class).hasMessageContaining("no longer live");
        when(campaign.getStatus()).thenReturn(CampaignStatus.ACTIVE);
        when(campaignStatuses.isPublicCreator(3L)).thenReturn(false);
        assertThatThrownBy(() -> service.claim(1L, new ClaimRequest(PHONE, true)))
                .isInstanceOf(ProblemException.class).hasMessageContaining("not available");
        verifyNoInteractions(claims);
    }

    @Test
    void aCampaignWithoutAProjectionCannotIssueClaims() {
        when(campaignStatuses.findByIdForUpdate(2L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.claim(1L, new ClaimRequest(PHONE, true)))
                .isInstanceOf(ProblemException.class).hasMessageContaining("not available");
        verifyNoInteractions(claims);
    }

    @Test
    void scheduleUsesRestaurantTimeWithInclusiveStartAndExclusiveEnd() {
        when(offer.getValidDays()).thenReturn(Offer.bitsOf(List.of(DayOfWeek.FRIDAY)));
        when(offer.getValidFrom()).thenReturn(LocalTime.NOON);
        when(offer.getValidTo()).thenReturn(LocalTime.of(13, 0));
        ZoneId beirut = ZoneId.of("Asia/Beirut");
        assertThat(OfferClaimService.withinSchedule(offer, NOW, beirut)).isTrue();
        assertThat(OfferClaimService.withinSchedule(offer, NOW.minusSeconds(1), beirut)).isFalse();
        assertThat(OfferClaimService.withinSchedule(offer, NOW.plusSeconds(3600), beirut)).isFalse();
        assertThat(OfferClaimService.withinSchedule(offer, NOW.plusSeconds(86400), beirut)).isFalse();
    }

    @Test
    void readsAnExistingClaimWithoutEchoingItsToken() {
        when(claims.findByQrToken(TOKEN)).thenReturn(Optional.of(new OfferClaim(1L, new byte[0], "", TOKEN, NOW)));
        assertThat(service.get(TOKEN).status()).isEqualTo(ClaimResponse.Status.UNUSED);
        assertThat(service.get(TOKEN).qrToken()).isNull();
        when(offer.getExpiresAt()).thenReturn(NOW);
        assertThat(service.get(TOKEN).status()).isEqualTo(ClaimResponse.Status.UNAVAILABLE);
    }

    @Test
    void phoneProtectionNormalizesAndScopesLookupAndRandomizesEncryption() {
        assertThat(ClaimPhonePrivacy.normalize("03 123 456")).isEqualTo("+9613123456");
        assertThat(privacy.hash(1L, PHONE)).matches("[a-f0-9]{64}").isNotEqualTo(privacy.hash(2L, PHONE));
        byte[] ciphertext = privacy.encrypt(PHONE);
        assertThat(new String(ciphertext, StandardCharsets.UTF_8)).doesNotContain(PHONE);
        assertThat(ciphertext).isNotEqualTo(privacy.encrypt(PHONE));
    }

    @Test
    void theBrandSeesOnlyTheCountryCodeAndTheLastTwoDigits() {
        assertThat(privacy.masked(privacy.encrypt(PHONE))).isEqualTo("+1 ********23");
        assertThat(privacy.masked(privacy.encrypt(ClaimPhonePrivacy.normalize("03 123 456"))))
                .isEqualTo("+961 *****56");
    }

    @Test
    void aNumberThatCannotBeReadIsHiddenCompletely() {
        var otherKey = new ClaimPhonePrivacy(testKey(3), testKey(2));
        assertThat(otherKey.masked(privacy.encrypt(PHONE))).isEqualTo(ClaimPhonePrivacy.HIDDEN_PHONE);
        assertThat(privacy.masked(new byte[5])).isEqualTo(ClaimPhonePrivacy.HIDDEN_PHONE);
        assertThat(new ClaimPhonePrivacy("", "").masked(privacy.encrypt(PHONE)))
                .isEqualTo(ClaimPhonePrivacy.HIDDEN_PHONE);
    }

    static String testKey(int marker) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) marker;
        return Base64.getEncoder().encodeToString(bytes);
    }
}
