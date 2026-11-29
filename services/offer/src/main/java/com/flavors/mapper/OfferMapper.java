package com.flavors.mapper;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.dto.OfferResponse;
import com.flavors.entity.Offer;
import com.flavors.entity.OfferCampaign;
import com.flavors.enums.OfferState;
import com.flavors.repository.OfferBrandReader;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.springframework.stereotype.Component;

/** Converts an offer into what the brand's offer page shows. */
@Component
public class OfferMapper {

    private static final DateTimeFormatter HOURS = DateTimeFormatter.ofPattern("HH:mm");
    private final OfferBrandReader brands;

    public OfferMapper(OfferBrandReader brands) {
        this.brands = brands;
    }

    /**
     * @param zone the restaurant's time zone: the offer stops at midnight there, so the expiry day is read there too
     */
    public OfferResponse toResponse(Offer offer, OfferCampaign campaign, ZoneId zone, long redemptions, OfferState state,
                                    boolean editable) {
        return new OfferResponse(
                offer.getId(),
                offer.getCampaignId(),
                campaign.getCreatorId(),
                offer.getDiscountPercent(),
                expiresOn(offer, zone),
                offer.getExpiresAt(),
                Offer.daysOf(offer.getValidDays()),
                hours(offer.getValidFrom()),
                hours(offer.getValidTo()),
                offer.isAllBranches(),
                offer.getBranchIds().stream().sorted().toList(),
                offer.getMinPurchaseCents(),
                offer.getMaxRedemptions(),
                offer.getPerPersonLimit(),
                redemptions,
                state,
                editable,
                offer.getUpdatedAt());
    }

    public InternalOffersV1.LiveOffer toStorefront(Offer offer, OfferCampaign campaign, ZoneId zone) {
        long brandId = campaign.getBrandId();
        String restaurant = brands.businessName(brandId).orElse("Restaurant");
        List<InternalOffersV1.Location> branches = brands.branches(brandId).stream()
                .filter(branch -> offer.isAllBranches() || offer.getBranchIds().contains(branch.id()))
                .map(branch -> new InternalOffersV1.Location(branch.name(), branch.location()))
                .toList();
        return new InternalOffersV1.LiveOffer(offer.getId(), restaurant, offer.getDiscountPercent(),
                expiresOn(offer, zone), Offer.daysOf(offer.getValidDays()), hours(offer.getValidFrom()),
                hours(offer.getValidTo()), offer.getMinPurchaseCents(), offer.getPerPersonLimit(), branches);
    }

    private static LocalDate expiresOn(Offer offer, ZoneId zone) {
        // expiresAt is the midnight that ends the expiry day, so the day itself is the one before it.
        return LocalDate.ofInstant(offer.getExpiresAt(), zone).minusDays(1);
    }

    /** Hours and minutes lose nothing: the service only stores whole minutes. */
    private static String hours(LocalTime time) {
        return time == null ? null : time.format(HOURS);
    }
}
