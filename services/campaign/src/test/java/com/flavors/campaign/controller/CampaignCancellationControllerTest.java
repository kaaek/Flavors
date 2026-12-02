package com.flavors.campaign.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.campaign.dto.CancelCampaignResponse;
import com.flavors.campaign.dto.CancellationOptionsResponse;
import com.flavors.campaign.dto.PostingExtensionResponse;
import com.flavors.campaign.dto.CreatorWarningResponse;
import com.flavors.campaign.dto.ProfileWarningResponse;
import com.flavors.campaign.service.CampaignCancellationService;
import com.flavors.campaign.service.CampaignCancellationService.Side;
import com.flavors.config.SecurityConfig;
import com.flavors.dto.CurrentUser;
import com.flavors.enums.Role;
import com.flavors.exception.CampaignCancellationException;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.CancellationRequiresDisputeException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** UC-F9.1 at the web boundary: routes per role, the idempotency header, and the problem answers (404, 409). */
@WebMvcTest(CampaignCancellationController.class)
@Import(SecurityConfig.class)
class CampaignCancellationControllerTest {

    private static final CurrentUser BRAND = new CurrentUser(9, "brand@example.com", Role.BRAND, "x", true);
    private static final CurrentUser CREATOR = new CurrentUser(7, "creator@example.com", Role.CREATOR, "x", true);
    private static final CancelCampaignResponse REFUNDED = new CancelCampaignResponse(42, "CANCELLED", "BEFORE_WORK",
            "FULL_REFUND", true, true, 3L);

    @Autowired
    MockMvc mvc;

    @MockitoBean
    CampaignCancellationService service;

    @Test
    void theBrandCancelsAndTheKeyReachesTheService() throws Exception {
        given(service.cancel(Side.BRAND, 9, 42, "k-1")).willReturn(REFUNDED);

        mvc.perform(post("/api/brand/campaigns/42/cancel").with(user(BRAND)).with(csrf()).header("Idempotency-Key", "k-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("FULL_REFUND"))
                .andExpect(jsonPath("$.warningIssued").value(true))
                .andExpect(jsonPath("$.refundPending").value(true));
    }

    @Test
    void theCreatorCancelsOnHerOwnRoute() throws Exception {
        given(service.cancel(Side.CREATOR, 7, 42, "k-2")).willReturn(REFUNDED);

        mvc.perform(post("/api/creator/campaigns/42/cancel").with(user(CREATOR)).with(csrf()).header("Idempotency-Key", "k-2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        verify(service).cancel(Side.CREATOR, 7, 42, "k-2");
    }

    @Test
    void aMissingKeyIsLeftToTheServiceWhichAnswers400() throws Exception {
        given(service.cancel(eq(Side.BRAND), eq(9L), eq(42L), any())).willThrow(
                new com.flavors.exception.ValidationFailedException("Idempotency-Key", "Send an Idempotency-Key header."));

        mvc.perform(post("/api/brand/campaigns/42/cancel").with(user(BRAND)).with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void theWrongRoleOrNobodyCannotCancelOnTheOtherSidesRoute() throws Exception {
        mvc.perform(post("/api/brand/campaigns/42/cancel").with(user(CREATOR)).with(csrf()).header("Idempotency-Key", "k"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/creator/campaigns/42/cancel").with(user(BRAND)).with(csrf()).header("Idempotency-Key", "k"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/brand/campaigns/42/cancel").with(csrf()).header("Idempotency-Key", "k"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/brand/campaigns/42/cancel").with(user(BRAND)).header("Idempotency-Key", "k"))
                .andExpect(status().isForbidden()); // no csrf
        verifyNoInteractions(service);
    }

    @Test
    void problemsAreAnsweredInTheExistingConvention() throws Exception {
        given(service.cancel(eq(Side.BRAND), eq(9L), eq(42L), any()))
                .willThrow(new CampaignNotFoundException())
                .willThrow(new CampaignCancellationException("This campaign is already cancelled."))
                .willThrow(new CancellationRequiresDisputeException("Work has started: dispute process."));

        mvc.perform(post("/api/brand/campaigns/42/cancel").with(user(BRAND)).with(csrf()).header("Idempotency-Key", "a"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/brand/campaigns/42/cancel").with(user(BRAND)).with(csrf()).header("Idempotency-Key", "b"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail").value("This campaign is already cancelled."));
        mvc.perform(post("/api/brand/campaigns/42/cancel").with(user(BRAND)).with(csrf()).header("Idempotency-Key", "c"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.title").value("Cancellation needs a dispute"));
    }

    @Test
    void whatACancelWouldDoIsReadPerRole() throws Exception {
        var options = new CancellationOptionsResponse(true, "BEFORE_WORK", "FULL_REFUND", true, null, false, false,
                LocalDate.parse("2026-12-30"), null);
        given(service.options(Side.BRAND, 9, 42)).willReturn(options);
        given(service.options(Side.CREATOR, 7, 42)).willReturn(options);

        mvc.perform(get("/api/brand/campaigns/42/cancellation").with(user(BRAND)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.stage").value("BEFORE_WORK"));
        mvc.perform(get("/api/creator/campaigns/42/cancellation").with(user(CREATOR)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.warnsCanceller").value(true));
        mvc.perform(get("/api/brand/campaigns/42/cancellation").with(user(CREATOR))).andExpect(status().isForbidden());
    }

    @Test
    void theBrandExtendsThePostingDateWithADate() throws Exception {
        given(service.extendPostingDate(9, 42, LocalDate.parse("2026-12-20")))
                .willReturn(new PostingExtensionResponse(42, LocalDate.parse("2026-12-20"), true));

        mvc.perform(post("/api/brand/campaigns/42/posting-extension").with(user(BRAND)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"lastPostingDate\":\"2026-12-20\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.postingExtensionUsed").value(true));
    }

    @Test
    void anExtensionWithoutADateOrFromACreatorNeverReachesTheService() throws Exception {
        mvc.perform(post("/api/brand/campaigns/42/posting-extension").with(user(BRAND)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/brand/campaigns/42/posting-extension").with(user(CREATOR)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"lastPostingDate\":\"2026-12-20\"}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void theWarningsOnTheCallersProfileAreReadOnEachRolesRoute() throws Exception {
        var warning = new ProfileWarningResponse(42, "Cancelled campaign X", Instant.parse("2026-12-01T10:00:00Z"));
        given(service.warnings(9)).willReturn(List.of(warning));
        given(service.warnings(7)).willReturn(List.of());

        mvc.perform(get("/api/brand/warnings").with(user(BRAND)))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].campaignId").value(42));
        mvc.perform(get("/api/creator/warnings").with(user(CREATOR)))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void aBrandReadsACreatorsWarningsButNoOneElseDoes() throws Exception { // FR-F9.2: shown on the creator's profile
        given(service.creatorWarnings(7)).willReturn(List.of(new CreatorWarningResponse(Instant.parse("2026-12-01T10:00:00Z"))));

        mvc.perform(get("/api/brand/creators/7/warnings").with(user(BRAND)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].createdAt").value("2026-12-01T10:00:00Z"))
                .andExpect(jsonPath("$[0].campaignId").doesNotExist())
                .andExpect(jsonPath("$[0].reason").doesNotExist());
        mvc.perform(get("/api/brand/creators/7/warnings").with(user(CREATOR))).andExpect(status().isForbidden());
        mvc.perform(get("/api/brand/creators/7/warnings")).andExpect(status().isUnauthorized());
    }
}
