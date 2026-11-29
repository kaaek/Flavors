package com.flavors.controller;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.dto.ClaimRequest;
import com.flavors.dto.ClaimResponse;
import com.flavors.service.impl.OfferClaimService;
import com.flavors.support.WebSliceConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(OfferClaimController.class)
@Import(WebSliceConfig.class)
class OfferClaimControllerTest {
    @Autowired
    MockMvc mvc;

    @MockitoBean
    OfferClaimService claims;

    @Test
    void anonymousDinerCanClaimButPostStillNeedsCsrf() throws Exception {
        String body = """
                {"phone":"+12025550123","consentAccepted":true}
                """;
        var post = post("/api/public/offers/1/claims").contentType(MediaType.APPLICATION_JSON).content(body);
        var csrf = mvc.perform(post).andExpect(status().isForbidden()).andReturn()
                .getResponse().getCookie("XSRF-TOKEN");
        verifyNoInteractions(claims);

        String token = "a".repeat(43);
        when(claims.claim(1L, new ClaimRequest("+12025550123", true)))
                .thenReturn(new ClaimResponse(token, ClaimResponse.Status.UNUSED, null));
        mvc.perform(post.cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.qrToken").value(token))
                .andExpect(jsonPath("$.phone").doesNotExist())
                .andExpect(jsonPath("$.phoneHash").doesNotExist());
    }

    @Test
    void theSavedPageReadsItsClaimTokenFromAHeader() throws Exception {
        String token = "a".repeat(43);
        when(claims.get(token)).thenReturn(new ClaimResponse(null, ClaimResponse.Status.REDEEMED, null));
        mvc.perform(get("/api/public/claims").header("X-Claim-Token", token))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("REDEEMED"))
                .andExpect(jsonPath("$.qrToken").doesNotExist());
    }
}
