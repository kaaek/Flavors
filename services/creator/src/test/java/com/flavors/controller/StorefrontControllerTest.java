package com.flavors.controller;

import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.dto.StorefrontResponse;
import com.flavors.service.impl.StorefrontService;
import com.flavors.support.RegistrationWebSliceConfig;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(StorefrontController.class)
@ContextConfiguration(classes = {StorefrontController.class, RegistrationWebSliceConfig.class})
class StorefrontControllerTest {

    @Autowired MockMvc mvc;
    @MockitoBean StorefrontService service;
    @MockitoBean JwtDecoder decoder;

    @Test
    void anonymousVisitorCanReadPublishedStorefront() throws Exception {
        when(service.publicStorefront("lara-7")).thenReturn(page());
        mvc.perform(get("/api/public/storefronts/lara-7"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.displayName").value("Lara"))
                .andExpect(jsonPath("$.offers").isEmpty());
    }

    @Test
    void privateCreatorEndpointRequiresCreatorRole() throws Exception {
        mvc.perform(get("/api/creator/storefront")).andExpect(status().isUnauthorized());
        authenticate("brand-token", 9, "BRAND");
        mvc.perform(get("/api/creator/storefront").header("Authorization", "Bearer brand-token"))
                .andExpect(status().isForbidden());
    }

    @Test
    void creatorUsesTheJwtSubjectForTheirOwnStorefront() throws Exception {
        authenticate("creator-token", 7, "CREATOR");
        when(service.ownStorefront(7)).thenReturn(page());
        mvc.perform(get("/api/creator/storefront").header("Authorization", "Bearer creator-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slug").value("lara-7"))
                .andExpect(jsonPath("$.offers").isEmpty());
        verify(service).ownStorefront(7);
    }

    @Test
    void unpublishedStorefrontReturnsNotFound() throws Exception {
        when(service.publicStorefront("missing"))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "Storefront not found"));
        mvc.perform(get("/api/public/storefronts/missing")).andExpect(status().isNotFound());
    }

    private void authenticate(String token, long id, String role) {
        when(decoder.decode(token)).thenReturn(Jwt.withTokenValue(token).header("alg", "RS256")
                .subject(Long.toString(id)).claim("role", role).build());
    }

    private static StorefrontResponse page() {
        return new StorefrontResponse("Lara", null, "Food", "Beirut", "lara-7", List.of());
    }
}
