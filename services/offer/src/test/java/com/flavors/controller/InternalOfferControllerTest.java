package com.flavors.controller;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.repository.RedemptionRepository;
import com.flavors.service.OfferService;
import com.flavors.service.impl.RedemptionDetailsService;
import com.flavors.support.WebSliceConfig;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(InternalOfferController.class)
@Import(WebSliceConfig.class)
class InternalOfferControllerTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    OfferService offers;

    @MockitoBean
    RedemptionRepository redemptions;

    @MockitoBean
    RedemptionDetailsService redemptionDetails;

    @Test
    void anInternalCallGetsOnlyPublicOfferFields() throws Exception {
        when(offers.listLiveForCreator(7L)).thenReturn(List.of(new InternalOffersV1.LiveOffer(
                42L, "Karim Burgers", 20, LocalDate.of(2030, 2, 1), List.of(DayOfWeek.FRIDAY),
                "12:00", "15:30", 2000L, 1, List.of(new InternalOffersV1.Location("Hamra", "Beirut")))));

        mvc.perform(get(InternalOffersV1.STOREFRONT_PATH, 7).header(InternalOffersV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers[0].id").value(42))
                .andExpect(jsonPath("$.offers[0].expiresOn").value("2030-02-01"))
                .andExpect(jsonPath("$.offers[0].branches[0].name").value("Hamra"))
                .andExpect(jsonPath("$.offers[0].campaignId").doesNotExist())
                .andExpect(jsonPath("$.offers[0].creatorId").doesNotExist());
    }

    @Test
    void noOrWrongKeyNeverReadsOffers() throws Exception {
        mvc.perform(get(InternalOffersV1.STOREFRONT_PATH, 7)).andExpect(status().isUnauthorized());
        mvc.perform(get(InternalOffersV1.STOREFRONT_PATH, 7).header(InternalOffersV1.KEY_HEADER, "wrong-key"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(offers);
    }

    @Test
    void redemptionDetailsCarryOnlyTheMaskedPhone() throws Exception {
        when(redemptionDetails.details(42L)).thenReturn(new InternalOffersV1.RedemptionDetails(12,
                List.of(new InternalOffersV1.BranchTotal(11L, "Hamra", 3, 30_000, 6_000)),
                List.of(new InternalOffersV1.RedemptionRow(Instant.parse("2030-01-02T08:00:00Z"), 11L, "Hamra",
                        10_000, 2_000, "+961 *****56"))));

        mvc.perform(get(InternalOffersV1.REDEMPTION_DETAILS_PATH, 42)
                        .header(InternalOffersV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.qrCodesIssued").value(12))
                .andExpect(jsonPath("$.branches[0].branchName").value("Hamra"))
                .andExpect(jsonPath("$.recent[0].redeemedAt").value("2030-01-02T08:00:00Z"))
                .andExpect(jsonPath("$.recent[0].maskedPhone").value("+961 *****56"))
                .andExpect(jsonPath("$.recent[0].phone").doesNotExist());
    }

    @Test
    void noOrWrongKeyNeverReadsRedemptionDetails() throws Exception {
        mvc.perform(get(InternalOffersV1.REDEMPTION_DETAILS_PATH, 42)).andExpect(status().isUnauthorized());
        mvc.perform(get(InternalOffersV1.REDEMPTION_DETAILS_PATH, 42)
                        .header(InternalOffersV1.KEY_HEADER, "wrong-key"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(redemptionDetails);
    }
}
