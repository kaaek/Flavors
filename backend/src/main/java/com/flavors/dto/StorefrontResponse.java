package com.flavors.dto;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import java.util.List;

/** Public-only fields; never exposes accounts, diner data, internal campaign financials or redemption identities. */
public record StorefrontResponse(String displayName, String bio, String foodCategory, String location,
                                 String slug, List<InternalOffersV1.LiveOffer> offers) {
}
