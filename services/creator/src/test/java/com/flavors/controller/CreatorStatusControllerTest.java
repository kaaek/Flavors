package com.flavors.controller;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.dto.CreatorStatusResponse;
import com.flavors.enums.VerificationStatus;
import com.flavors.exception.CreatorNotFoundException;
import com.flavors.service.CreatorStatusService;
import com.flavors.support.RegistrationWebSliceConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(CreatorStatusController.class)
@ContextConfiguration(classes = {CreatorStatusController.class, RegistrationWebSliceConfig.class})
class CreatorStatusControllerTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    CreatorStatusService statuses;

    @MockitoBean
    JwtDecoder jwtDecoder;

    @Test // TC-F20.1.4
    void aPendingCreatorSeesPendingApproval() throws Exception {
        when(statuses.statusOf(7L)).thenReturn(new CreatorStatusResponse(VerificationStatus.PENDING_APPROVAL, null));

        token("creator-token", 7, "CREATOR");
        mvc.perform(get("/api/creator/status").header("Authorization", "Bearer creator-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verificationStatus").value("PENDING_APPROVAL"));
    }

    @Test
    void aBrandCannotSeeCreatorStatus() throws Exception {
        token("brand-token", 8, "BRAND");
        mvc.perform(get("/api/creator/status").header("Authorization", "Bearer brand-token"))
                .andExpect(status().isForbidden());
    }

    @Test
    void anonymousCallerCannotSeeCreatorStatus() throws Exception {
        mvc.perform(get("/api/creator/status")).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectedCreatorSeesTheirRejectionReason() throws Exception {
        token("creator-token", 7, "CREATOR");
        when(statuses.statusOf(7)).thenReturn(new CreatorStatusResponse(VerificationStatus.REJECTED, "Reconnect."));
        mvc.perform(get("/api/creator/status").header("Authorization", "Bearer creator-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verificationStatus").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("Reconnect."));
    }

    @Test
    void missingProfileReturnsNotFound() throws Exception {
        token("creator-token", 7, "CREATOR");
        when(statuses.statusOf(7)).thenThrow(new CreatorNotFoundException(7));
        mvc.perform(get("/api/creator/status").header("Authorization", "Bearer creator-token"))
                .andExpect(status().isNotFound());
    }

    private void token(String value, long id, String role) {
        when(jwtDecoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(Long.toString(id)).claim("role", role).build());
    }
}
