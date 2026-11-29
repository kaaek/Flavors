package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.flavors.dto.StorefrontResponse.Location;
import com.flavors.entity.CreatorProfile;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.IdentityRegistrationReadRepository;
import com.flavors.repository.StorefrontReadRepository;
import com.flavors.repository.StorefrontReadRepository.OfferCandidate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class StorefrontServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-27T10:00:00Z");
    private final CreatorProfileRepository creators = mock(CreatorProfileRepository.class);
    private final IdentityRegistrationReadRepository users = mock(IdentityRegistrationReadRepository.class);
    private final StorefrontReadRepository offers = mock(StorefrontReadRepository.class);
    private final StorefrontService service = new StorefrontService(creators, users, offers,
            Clock.fixed(NOW, ZoneId.of("UTC")), ZoneId.of("Asia/Beirut"));
    private CreatorProfile profile;

    @BeforeEach
    void approvedCreator() {
        profile = new CreatorProfile(7L, "Lara Eats", "Burgers", "Beirut", 0, 0);
        profile.approve(1L, "lara-eats", NOW);
        when(creators.findByStorefrontSlug("lara-eats")).thenReturn(Optional.of(profile));
        when(creators.findById(7L)).thenReturn(Optional.of(profile));
        when(users.statusOf(7L)).thenReturn(Optional.of("ACTIVE"));
    }

    @Test
    void anonymousStorefrontHasLiveOffersWithPublicConditionsOnly() {
        OfferCandidate offer = offer(11L, NOW.plusSeconds(86400), null);
        when(offers.findPublicCandidates(7L, NOW)).thenReturn(List.of(offer));
        when(offers.campaignBrandId(11L)).thenReturn(Optional.of(9L));
        when(offers.brandName(9L)).thenReturn(Optional.of("Burger House"));
        when(offers.offerBranches(9L, 11L, true)).thenReturn(List.of(new Location("Downtown", "Beirut")));

        var page = service.publicStorefront("lara-eats");
        assertThat(page.displayName()).isEqualTo("Lara Eats");
        assertThat(page.offers()).hasSize(1);
        assertThat(page.offers().getFirst().restaurant()).isEqualTo("Burger House");
        assertThat(page.offers().getFirst().discountPercent()).isEqualTo(20);
        assertThat(page.offers().getFirst().branches().getFirst().name()).isEqualTo("Downtown");
    }

    @Test
    void expiredAndFullyRedeemedOffersNeverAppearEvenIfQueried() {
        OfferCandidate full = offer(11L, NOW.plusSeconds(86400), 2);
        OfferCandidate expired = offer(12L, NOW, null);
        when(offers.findPublicCandidates(7L, NOW)).thenReturn(List.of(full, expired));
        when(offers.countRedemptions(11L)).thenReturn(2L);
        assertThat(service.publicStorefront("lara-eats").offers()).isEmpty();
    }

    @Test
    void noOffersGivesEmptyStorefrontNot404() {
        assertThat(service.publicStorefront("lara-eats").offers()).isEmpty();
    }

    @Test
    void unknownSlugAndUnapprovedOrSuspendedCreatorsAreHidden() {
        assertThatThrownBy(() -> service.publicStorefront("not-a-storefront"))
                .isInstanceOf(ResponseStatusException.class);
        when(users.statusOf(7L)).thenReturn(Optional.of("SUSPENDED"));
        assertThatThrownBy(() -> service.publicStorefront("lara-eats"))
                .isInstanceOf(ResponseStatusException.class);
    }

    private static OfferCandidate offer(long id, Instant expires, Integer max) {
        return new OfferCandidate(id, id, (short) 20, expires, (short) 127, null, null, true, 0, max, (short) 1);
    }
}
