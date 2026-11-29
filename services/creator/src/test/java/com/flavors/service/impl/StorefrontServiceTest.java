package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.flavors.client.StorefrontOfferClient;
import com.flavors.dto.StorefrontResponse;
import com.flavors.dto.StorefrontResponse.Location;
import com.flavors.entity.CreatorProfile;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.IdentityRegistrationReadRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class StorefrontServiceTest {
    private final CreatorProfileRepository creators = mock(CreatorProfileRepository.class);
    private final IdentityRegistrationReadRepository users = mock(IdentityRegistrationReadRepository.class);
    private final StorefrontOfferClient offers = mock(StorefrontOfferClient.class);
    private final StorefrontService service = new StorefrontService(creators, users, offers);
    private CreatorProfile profile;

    @BeforeEach
    void approvedCreator() {
        profile = new CreatorProfile(7L, "Lara Eats", "Burgers", "Beirut", 0, 0);
        profile.approve(1L, "lara-eats", Instant.parse("2026-11-27T10:00:00Z"));
        when(creators.findByStorefrontSlug("lara-eats")).thenReturn(Optional.of(profile));
        when(creators.findById(7L)).thenReturn(Optional.of(profile));
        when(users.statusOf(7L)).thenReturn(Optional.of("ACTIVE"));
    }

    @Test
    void publicStorefrontUsesOfferServiceWithoutReevaluatingItsEligibility() {
        var selected = new StorefrontResponse.LiveOffer(11L, "Burger House", 20,
                LocalDate.of(2030, 2, 1), List.of(), "12:00", "15:30", 2000L, 1,
                List.of(new Location("Downtown", "Beirut")));
        when(offers.listLiveForCreator(7L)).thenReturn(List.of(selected));
        var page = service.publicStorefront("lara-eats");
        assertThat(page.displayName()).isEqualTo("Lara Eats");
        assertThat(page.offers()).containsExactly(selected);
        assertThat(service.ownStorefront(7L)).isEqualTo(page);
        verify(offers, times(2)).listLiveForCreator(7L);
    }

    @Test
    void approvedCreatorWithNoLiveOffersStillHasAStorefront() {
        assertThat(service.publicStorefront("lara-eats").offers()).isEmpty();
        verify(offers).listLiveForCreator(7L);
    }

    @Test
    void unknownSlugAndInactiveCreatorDoNotCallOfferService() {
        assertThatThrownBy(() -> service.publicStorefront("unknown"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        when(users.statusOf(7L)).thenReturn(Optional.of("SUSPENDED"));
        assertThatThrownBy(() -> service.publicStorefront("lara-eats"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        verifyNoInteractions(offers);
    }

    @Test
    void offerServiceOutagePropagatesServiceUnavailable() {
        when(offers.listLiveForCreator(7L))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Offers are temporarily unavailable."));
        assertThatThrownBy(() -> service.publicStorefront("lara-eats"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }
}
