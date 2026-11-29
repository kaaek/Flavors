package com.flavors.contracts.internal.v1;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;

/** Read-only storefront lookup over the internal network, guarded by the shared internal API key. */
public final class InternalOffersV1 {

    public static final String KEY_HEADER = InternalUsersV1.KEY_HEADER;
    public static final String STOREFRONT_PATH = "/internal/offers/v1/storefront/{creatorId}";

    private InternalOffersV1() {
    }

    public record StorefrontOffers(List<LiveOffer> offers) {
    }

    public record LiveOffer(long id, String restaurant, int discountPercent, LocalDate expiresOn,
                            List<DayOfWeek> validDays, String validFrom, String validTo,
                            long minPurchaseCents, int perPersonLimit, List<Location> branches) {
    }

    public record Location(String name, String location) {
    }
}
