package com.flavors.campaign.controller;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.campaign.dto.AdminDisputeDetailResponse;
import com.flavors.campaign.dto.AdminDisputeSummaryResponse;
import com.flavors.campaign.dto.DisputeEvidenceRequest;
import com.flavors.campaign.dto.DisputeResponse;
import com.flavors.campaign.service.DisputeService;
import com.flavors.campaign.service.DisputeService.Side;
import com.flavors.config.SecurityConfig;
import com.flavors.dto.CurrentUser;
import com.flavors.enums.Role;
import com.flavors.exception.DisputeConflictException;
import com.flavors.exception.DisputeNotFoundException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** UC-F8.1 at the web boundary: routes per role, the admin routes' second factor, and the problem answers (404, 409). */
@WebMvcTest({DisputeController.class, AdminDisputeController.class})
@Import(SecurityConfig.class)
class DisputeControllerTest {

    private static final CurrentUser BRAND = new CurrentUser(9, "brand@example.com", Role.BRAND, "x", true);
    private static final CurrentUser CREATOR = new CurrentUser(7, "creator@example.com", Role.CREATOR, "x", true);
    private static final Instant T = Instant.parse("2026-11-26T10:00:00Z");
    private static final DisputeResponse OPEN = new DisputeResponse(5, 42, "Summer", "DISPUTED", "REJECTION", "OPEN", T,
            T.plusSeconds(3 * 86400), T.plusSeconds(7 * 86400), true, "Missing delivery", 20000, null, null, null, null,
            List.of());
    private static final DisputeResponse DECIDED = new DisputeResponse(5, 42, "Summer", "DISPUTED", "REJECTION",
            "DECIDED", T, T.plusSeconds(3 * 86400), T.plusSeconds(7 * 86400), false, "Missing delivery", 20000, 60, T, null,
            new DisputeResponse.Settlement(12000, 1800, 10200, 8000), List.of());

    /** An admin as SecurityConfig builds one: the role, plus ROLE_ADMIN_MFA only when the token passed the second factor. */
    private static RequestPostProcessor admin(boolean secondFactor) {
        CurrentUser admin = new CurrentUser(1, "admin@example.com", Role.ADMIN, "x", true);
        return authentication(new UsernamePasswordAuthenticationToken(admin, null, secondFactor
                ? AuthorityUtils.createAuthorityList("ROLE_ADMIN", "ROLE_ADMIN_MFA")
                : AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    }

    @Autowired
    MockMvc mvc;

    @MockitoBean
    DisputeService service;

    @Test
    void eachSideReadsItsDisputeOnItsOwnRoute() throws Exception {
        given(service.view(Side.BRAND, 9, 42)).willReturn(OPEN);
        given(service.view(Side.CREATOR, 7, 42)).willReturn(OPEN);

        mvc.perform(get("/api/brand/campaigns/42/dispute").with(user(BRAND)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("OPEN"));
        mvc.perform(get("/api/creator/campaigns/42/dispute").with(user(CREATOR)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.canAddEvidence").value(true));
    }

    @Test
    void aSideAddsEvidenceAndItReachesTheServiceAsThatSide() throws Exception {
        given(service.addEvidence(Side.CREATOR, 7, 42, new DisputeEvidenceRequest("It was posted", "https://x.test/p")))
                .willReturn(OPEN);

        mvc.perform(post("/api/creator/campaigns/42/dispute/evidence").with(user(CREATOR)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"It was posted\",\"link\":\"https://x.test/p\"}"))
                .andExpect(status().isOk());
        verify(service).addEvidence(Side.CREATOR, 7, 42, new DisputeEvidenceRequest("It was posted", "https://x.test/p"));
    }

    @Test
    void thePartiesRoutesAreNotOpenToTheOtherRoleOrToAnonymous() throws Exception {
        mvc.perform(get("/api/brand/campaigns/42/dispute").with(user(CREATOR))).andExpect(status().isForbidden());
        mvc.perform(post("/api/creator/campaigns/42/dispute/evidence").with(user(BRAND)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"x\"}")).andExpect(status().isForbidden());
        mvc.perform(get("/api/creator/campaigns/42/dispute")).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void anotherPartysDisputeAnswers404AndAClosedEvidenceWindowAnswers409() throws Exception {
        given(service.view(Side.BRAND, 9, 43)).willThrow(new DisputeNotFoundException());
        given(service.addEvidence(Side.BRAND, 9, 42, new DisputeEvidenceRequest("late", null)))
                .willThrow(new DisputeConflictException("The three days for evidence have passed."));

        mvc.perform(get("/api/brand/campaigns/43/dispute").with(user(BRAND))).andExpect(status().isNotFound());
        mvc.perform(post("/api/brand/campaigns/42/dispute/evidence").with(user(BRAND)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"late\"}"))
                .andExpect(status().isConflict());
    }

    // ---- the admin: only an admin who passed the second factor ----------------------------------------------------------

    @Test
    void anAdminWithTheSecondFactorListsReviewsAndDecides() throws Exception {
        given(service.listOpen()).willReturn(List.of(new AdminDisputeSummaryResponse(5, 42, "Summer", "Burger Co", "Lara",
                "REJECTION", T, T, T, false, 2, 20000)));
        given(service.detail(5)).willReturn(new AdminDisputeDetailResponse(OPEN, "Burger Co", "Lara", "FROZEN", 9L, false,
                null));
        given(service.decide(1, 5, 60)).willReturn(DECIDED);

        mvc.perform(get("/api/admin/disputes").with(admin(true)))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].campaignName").value("Summer"));
        mvc.perform(get("/api/admin/disputes/5").with(admin(true)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.escrowStatus").value("FROZEN"));
    }

    @Test
    void theDecisionTakesThePercentFromTheBodyAndTheAdminFromTheLogin() throws Exception {
        given(service.decide(1, 5, 60)).willReturn(DECIDED);

        mvc.perform(post("/api/admin/disputes/5/decision")
                        .with(admin(true)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"creatorSharePercent\":60}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.creatorSharePercent").value(60))
                .andExpect(jsonPath("$.settlement.creatorNetCents").value(10200));
        verify(service).decide(1, 5, 60);
    }

    @Test
    void aSecondDifferentDecisionAnswers409() throws Exception {
        given(service.decide(1, 5, 30)).willThrow(new DisputeConflictException("This dispute was already decided."));

        mvc.perform(post("/api/admin/disputes/5/decision")
                        .with(admin(true)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"creatorSharePercent\":30}"))
                .andExpect(status().isConflict());
    }

    @Test
    void aPercentOutsideZeroToOneHundredOrMissingIsRefusedBeforeTheService() throws Exception {
        for (String body : List.of("{\"creatorSharePercent\":101}", "{\"creatorSharePercent\":-1}", "{}")) {
            mvc.perform(post("/api/admin/disputes/5/decision").with(admin(true)).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
    }

    @Test
    void anAdminWithoutTheSecondFactorAndEveryoneElseAreRefusedOnTheAdminRoutes() throws Exception {
        String body = "{\"creatorSharePercent\":60}";
        mvc.perform(get("/api/admin/disputes").with(admin(false))).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/disputes/5/decision").with(admin(false)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/disputes/5/decision").with(user(BRAND)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/disputes/5/decision").with(user(CREATOR)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/disputes")).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }
}
