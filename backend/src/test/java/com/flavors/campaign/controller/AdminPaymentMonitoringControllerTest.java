package com.flavors.campaign.controller;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.campaign.service.AdminPaymentMonitoringService;
import com.flavors.campaign.service.AdminPaymentMonitoringService.ResultPage;
import com.flavors.campaign.service.AdminPaymentMonitoringService.Status;
import com.flavors.config.SecurityConfig;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(AdminPaymentMonitoringController.class)
@Import(SecurityConfig.class)
class AdminPaymentMonitoringControllerTest {
    private static final String URL = "/api/admin/payments";
    @Autowired MockMvc mvc;
    @MockitoBean AdminPaymentMonitoringService monitoring;

    @Test
    void adminWithMfaCanReadListAndHistory() throws Exception {
        when(monitoring.list(1, 5, Status.REFUND_PENDING)).thenReturn(new ResultPage<>(List.of(), 1, 5, 8, 2));
        var admin = user("admin").roles("ADMIN", "ADMIN_MFA");
        mvc.perform(get(URL).param("page", "1").param("size", "5").param("status", "REFUND_PENDING").with(admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(8))
                .andExpect(jsonPath("$.totalPages").value(2));
        mvc.perform(get(URL + "/42").with(admin)).andExpect(status().isOk());
        verify(monitoring).get(42, 0, 20);
    }

    @ParameterizedTest
    @ValueSource(strings = {"BRAND", "CREATOR", "ADMIN"})
    void brandCreatorAndPasswordOnlyAdminAreForbidden(String role) throws Exception {
        for (String route : List.of(URL, URL + "/42")) {
            mvc.perform(get(route).with(user("user").roles(role))).andExpect(status().isForbidden());
        }
        verifyNoInteractions(monitoring);
    }

    @Test
    void anonymousRequestsAreUnauthorized() throws Exception {
        for (String route : List.of(URL, URL + "/42")) {
            mvc.perform(get(route)).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(monitoring);
    }

    @Test
    void unknownFilterIsRejected() throws Exception {
        mvc.perform(get(URL).param("status", "INVALID").with(user("admin").roles("ADMIN", "ADMIN_MFA")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(monitoring);
    }
}
