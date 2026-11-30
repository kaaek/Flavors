package com.flavors.support;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.dto.CurrentUser;
import com.flavors.enums.Role;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Exercise campaign details and review submission at points in the existing payment sagas. */
public final class CampaignReviewApiAssertions {

    private static final String CAMPAIGN = "/api/brand/campaigns/{id}";
    private static final String REVIEW = CAMPAIGN + "/review";

    private CampaignReviewApiAssertions() {
    }

    public static void assertIneligible(MockMvc mvc, long brandId, long campaignId) throws Exception {
        assertEligibility(mvc, brandId, campaignId, false);
        submit(mvc, brandId, campaignId, "Campaign feedback")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Campaign is not eligible for review"));
        mvc.perform(get(REVIEW, campaignId).with(user(brand(brandId))))
                .andExpect(status().isNoContent());
    }

    public static void assertEligibleAndSubmit(MockMvc mvc, long brandId, long campaignId) throws Exception {
        assertEligibility(mvc, brandId, campaignId, true);
        submit(mvc, brandId, campaignId, "Campaign feedback")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.rating").value(4))
                .andExpect(jsonPath("$.text").value("Campaign feedback"));
    }

    public static void assertBrandHasNoAccess(MockMvc mvc, long otherBrandId, long campaignId) throws Exception {
        mvc.perform(get(CAMPAIGN, campaignId).with(user(brand(otherBrandId))))
                .andExpect(status().isNotFound());
        mvc.perform(get(REVIEW, campaignId).with(user(brand(otherBrandId))))
                .andExpect(status().isNotFound());
        submit(mvc, otherBrandId, campaignId, "Another brand's feedback")
                .andExpect(status().isNotFound());
    }

    public static void assertDuplicateCannotChangeReview(MockMvc mvc, long brandId, long campaignId) throws Exception {
        submit(mvc, brandId, campaignId, "Changed feedback")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Campaign already reviewed"));
        mvc.perform(get(REVIEW, campaignId).with(user(brand(brandId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rating").value(4))
                .andExpect(jsonPath("$.text").value("Campaign feedback"));
    }

    private static void assertEligibility(MockMvc mvc, long brandId, long campaignId, boolean eligible) throws Exception {
        mvc.perform(get(CAMPAIGN, campaignId).with(user(brand(brandId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewEligible").value(eligible));
    }

    private static ResultActions submit(MockMvc mvc, long brandId, long campaignId, String feedback) throws Exception {
        return mvc.perform(post(REVIEW, campaignId).with(user(brand(brandId))).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"rating":4,"text":"%s"}
                        """.formatted(feedback)));
    }

    private static CurrentUser brand(long id) {
        return new CurrentUser(id, "brand-" + id + "@example.com", Role.BRAND, null, true);
    }
}
