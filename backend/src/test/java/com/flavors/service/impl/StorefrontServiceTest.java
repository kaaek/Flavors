package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.flavors.dto.StorefrontResponse;
import com.flavors.entity.AppUser;
import com.flavors.entity.CreatorProfile;
import com.flavors.enums.UserStatus;
import com.flavors.repository.AppUserRepository;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.service.impl.StorefrontService.StorefrontOfferClient;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class StorefrontServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-27T10:00:00Z");
    private final CreatorProfileRepository creators = mock(CreatorProfileRepository.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final StorefrontOfferClient offers = mock(StorefrontOfferClient.class);
    private final StorefrontService service = new StorefrontService(creators, users, offers);
    private CreatorProfile profile;

    @BeforeEach
    void approvedCreator() {
        profile = new CreatorProfile(7L, "Lara Eats", "Burgers", "Beirut", 0, 0);
        profile.approve(1L, "lara-eats", NOW);
        when(creators.findByStorefrontSlug("lara-eats")).thenReturn(Optional.of(profile));
        when(creators.findById(7L)).thenReturn(Optional.of(profile));
        AppUser user = mock(AppUser.class);
        when(user.getStatus()).thenReturn(UserStatus.ACTIVE);
        when(users.findById(7L)).thenReturn(Optional.of(user));
    }

    @Test
    void anonymousStorefrontHasLiveOffersWithPublicConditionsOnly() {
        var offer = new StorefrontResponse.LiveOffer(11L, "Burger House", 20, LocalDate.of(2026, 11, 30),
                List.of(DayOfWeek.MONDAY), "12:00", "15:30", 0, 1,
                List.of(new StorefrontResponse.Location("Downtown", "Beirut")));
        when(offers.listLiveForCreator(7L)).thenReturn(List.of(offer));

        var page = service.publicStorefront("lara-eats");
        assertThat(page.displayName()).isEqualTo("Lara Eats");
        assertThat(page.offers()).hasSize(1);
        assertThat(page.offers().getFirst().restaurant()).isEqualTo("Burger House");
        assertThat(page.offers().getFirst().discountPercent()).isEqualTo(20);
        assertThat(page.offers().getFirst().branches().getFirst().name()).isEqualTo("Downtown");
    }

    @Test
    void noOffersGivesEmptyStorefrontNot404() {
        assertThat(service.publicStorefront("lara-eats").offers()).isEmpty();
    }

    @Test
    void unknownSlugAndUnapprovedOrSuspendedCreatorsAreHidden() {
        assertThatThrownBy(() -> service.publicStorefront("not-a-storefront"))
                .isInstanceOf(ResponseStatusException.class);
        AppUser suspended = mock(AppUser.class);
        when(suspended.getStatus()).thenReturn(UserStatus.SUSPENDED);
        when(users.findById(7L)).thenReturn(Optional.of(suspended));
        assertThatThrownBy(() -> service.publicStorefront("lara-eats"))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(offers);
    }
}
