package com.flavors.campaign.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.then;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.BDDMockito.willThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.flavors.campaign.dto.CounterOfferResponse;
import com.flavors.campaign.enums.CounterOfferStatus;
import java.util.List;
import jakarta.servlet.http.Cookie;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import com.flavors.config.SecurityConfig;
import com.flavors.dto.CurrentUser;
import com.flavors.enums.Role;
import com.flavors.campaign.service.CampaignResponseService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.CampaignResponseStateException;

/**
 * The web side of responding to a campaign request (UC-F4.1): URLs, who may call them and the status codes.
 * The rules themselves are in CampaignResponseServiceImplTest; the service is a mock here.
 */
@WebMvcTest(CampaignResponseController.class)
@Import(SecurityConfig.class)
class CampaignResponseControllerTest {

    private static final CurrentUser LARA = new CurrentUser(7, "lara@example.com", Role.CREATOR, "{bcrypt}hash", true);
    private static final CurrentUser KARIM = new CurrentUser(9, "karim@example.com", Role.BRAND, "{bcrypt}hash", true);

    @Autowired
    MockMvc mvc;

    @MockitoBean
    CampaignResponseService service;

    private static MockHttpServletRequestBuilder spaPost(String path) {
        return post(path).cookie(new Cookie("XSRF-TOKEN", "token")).header("X-XSRF-TOKEN", "token");
    }

    @Test
    void onlyTheCreatorCanConfirmOrRefuseApprovedTerms() throws Exception {
        String base = "/api/creator/campaigns/42/counter-offer/";
        mvc.perform(spaPost(base + "confirm")).andExpect(status().isUnauthorized());
        mvc.perform(spaPost(base + "confirm").with(user(KARIM))).andExpect(status().isForbidden());
        mvc.perform(spaPost(base + "refuse").with(user(KARIM))).andExpect(status().isForbidden());
        then(service).shouldHaveNoInteractions();

        mvc.perform(spaPost(base + "confirm").with(user(LARA))).andExpect(status().isNoContent());
        mvc.perform(spaPost(base + "refuse").with(user(LARA))).andExpect(status().isNoContent());
        then(service).should().confirmCounterOffer(7L, 42L);
        then(service).should().refuseCounterOffer(7L, 42L);
    }

    @Test
    void aCreatorCanAccept() throws Exception {
        mvc.perform(spaPost("/api/creator/campaigns/42/accept").with(user(LARA)))
                .andExpect(status().isNoContent());

        then(service).should().acceptCampaign(7L, 42L);
    }

    @Test
    void aCreatorCanReject() throws Exception {
        mvc.perform(spaPost("/api/creator/campaigns/42/reject").with(user(LARA)))
                .andExpect(status().isNoContent());

        then(service).should().rejectCampaign(7L, 42L);
    }

    @Test
    void aCreatorCanCounterOffer() throws Exception {
        mvc.perform(spaPost("/api/creator/campaigns/42/counter-offer")
                        .with(user(LARA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"priceCents\": 60000}"))
                .andExpect(status().isNoContent());

        then(service).should().submitCounterOffer(eq(7L), eq(42L), any());
    }

    @Test
    void aNegativeCounterPriceIsRefused() throws Exception {
        mvc.perform(spaPost("/api/creator/campaigns/42/counter-offer")
                        .with(user(LARA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"priceCents\": -5}"))
                .andExpect(status().isBadRequest());

        then(service).shouldHaveNoInteractions();
    }

    @Test
    void aBrandCanApproveTheCounterOffer() throws Exception {
        mvc.perform(spaPost("/api/brand/campaigns/42/counter-offer/approve").with(user(KARIM)))
                .andExpect(status().isNoContent());

        then(service).should().approveCounterOffer(9L, 42L);
    }

    @Test
    void aBrandCanDeclineTheCounterOffer() throws Exception {
        mvc.perform(spaPost("/api/brand/campaigns/42/counter-offer/decline").with(user(KARIM)))
                .andExpect(status().isNoContent());

        then(service).should().declineCounterOffer(9L, 42L);
    }

    @Test
    void aBrandCannotAnswerOnBehalfOfACreator() throws Exception {
        mvc.perform(spaPost("/api/creator/campaigns/42/accept").with(user(KARIM)))
                .andExpect(status().isForbidden());

        then(service).shouldHaveNoInteractions();
    }

    @Test
    void aCreatorCannotApproveHerOwnCounterOffer() throws Exception {
        mvc.perform(spaPost("/api/brand/campaigns/42/counter-offer/approve").with(user(LARA)))
                .andExpect(status().isForbidden());

        then(service).shouldHaveNoInteractions();
    }

    @Test
    void anonymousIsNotLoggedIn() throws Exception {
        mvc.perform(spaPost("/api/creator/campaigns/42/accept"))
                .andExpect(status().isUnauthorized());
    }
    
    @Test
    void anUnknownCampaignIsA404WithAProblemBody() throws Exception {
        willThrow(new CampaignNotFoundException()).given(service).acceptCampaign(7L, 42L);

        mvc.perform(spaPost("/api/creator/campaigns/42/accept").with(user(LARA)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.title").value("Campaign not found"));
    }

    @Test
    void aRequestThatCannotBeAnsweredIsA409() throws Exception {
        willThrow(new CampaignResponseStateException("The response deadline for this request has passed."))
                .given(service).acceptCampaign(7L, 42L);

        mvc.perform(spaPost("/api/creator/campaigns/42/accept").with(user(LARA)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The response deadline for this request has passed."));
    }
   @Test
void aCreatorCanViewTheirCounterOffer() throws Exception {
    org.mockito.BDDMockito.given(service.getCounterOfferForCreator(7L, 42L))
            .willReturn(new CounterOfferResponse(
                    1L,
                    42L,
                    60000L,
                    List.of(),
                    CounterOfferStatus.PENDING,
                    null,
                    null));

    mvc.perform(get("/api/creator/campaigns/42/counter-offer").with(user(LARA)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(1))
            .andExpect(jsonPath("$.campaignId").value(42))
            .andExpect(jsonPath("$.priceCents").value(60000))
            .andExpect(jsonPath("$.status").value("PENDING"));

    then(service).should().getCounterOfferForCreator(7L, 42L);
}

@Test
void aBrandCanViewTheirCounterOffer() throws Exception {
    org.mockito.BDDMockito.given(service.getCounterOfferForBrand(9L, 42L))
            .willReturn(new CounterOfferResponse(
                    1L,
                    42L,
                    60000L,
                    List.of(),
                    CounterOfferStatus.PENDING,
                    null,
                    null));

    mvc.perform(get("/api/brand/campaigns/42/counter-offer").with(user(KARIM)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(1))
            .andExpect(jsonPath("$.campaignId").value(42))
            .andExpect(jsonPath("$.priceCents").value(60000))
            .andExpect(jsonPath("$.status").value("PENDING"));

        then(service).should().getCounterOfferForBrand(9L, 42L);
}
}