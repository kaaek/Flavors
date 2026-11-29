package com.flavors.campaign.controller;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.campaign.service.AdminCampaignService.CampaignView;
import com.flavors.config.SecurityConfig;
import com.flavors.dto.CurrentUser;
import com.flavors.enums.Role;
import com.flavors.exception.GlobalExceptionHandler;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(AdminCampaignController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class})
class AdminCampaignControllerTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    AdminCampaignService campaigns;

    @ParameterizedTest
    @ValueSource(strings = {"BRAND", "CREATOR", "ADMIN"})
    void unauthorizedRolesCannotRemoveCampaign(String role)
            throws Exception {

        mvc.perform(post("/api/admin/campaigns/10/removal")
                        .with(user("someone").roles(role))
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"Rules violation"}
                                """))
                .andExpect(status().isForbidden());

        verifyNoInteractions(campaigns);
    }

    @ParameterizedTest
    @ValueSource(strings = {"BRAND", "CREATOR", "ADMIN"})
    void unauthorizedRolesCannotViewCampaigns(String role)
            throws Exception {

        mvc.perform(get("/api/admin/campaigns")
                        .with(user("someone").roles(role)))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/admin/campaigns/10")
                        .with(user("someone").roles(role)))
                .andExpect(status().isForbidden());

        verifyNoInteractions(campaigns);
    }

    @Test
    void verifiedAdminCanRemoveCampaign() throws Exception {

        CurrentUser admin = new CurrentUser(
                99L, "admin@example.com", Role.ADMIN, "x", true);

        var authenticationToken =
                new UsernamePasswordAuthenticationToken(
                        admin,
                        null,
                        List.of(
                                new SimpleGrantedAuthority("ROLE_ADMIN"),
                                new SimpleGrantedAuthority("ROLE_ADMIN_MFA")));

        when(campaigns.remove(10L, 99L, "Rules violation"))
                .thenReturn(new CampaignView(
                        10L,
                        "Test campaign",
                        1L,
                        2L,
                        CampaignStatus.REMOVED,
                        null,
                        false));

        mvc.perform(post("/api/admin/campaigns/10/removal")
                        .with(authentication(authenticationToken))
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"Rules violation"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REMOVED"));

        verify(campaigns).remove(10L, 99L, "Rules violation");
    }

    @Test
    void unauthenticatedUserCannotViewCampaigns() throws Exception {

        mvc.perform(get("/api/admin/campaigns"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(campaigns);
    }
}