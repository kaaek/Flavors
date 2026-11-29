package com.flavors.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The security setup in the whole running app (JWT resource server, actuator),
 * for what RoleGuardTest's web-only slice can't see. Real tokens are in JwtResourceServerIT.
 * Login itself moved to the identity service (services/identity).
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class SecurityIT {

    @Autowired
    MockMvc mvc;

    @Test
    void oldAdminSessionWithoutMfaAuthorityCannotUseAdminApis() throws Exception {
        mvc.perform(post("/api/admin/payouts/1/review-evidence")
                        .with(user("old-admin").roles("ADMIN"))
                        .cookie(new Cookie("XSRF-TOKEN", "token")).header("X-XSRF-TOKEN", "token"))
                .andExpect(status().isForbidden());
    }

    @Test
    void oldAdminSessionCannotReadSharedApiOrProofFiles() throws Exception {
        mvc.perform(get("/api/me").with(user("old-admin").roles("ADMIN")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/proof-files/1").with(user("old-admin").roles("ADMIN")))
                .andExpect(status().isForbidden());
    }

    @Test
    void healthCheckIsPublic() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void sharedApisNeedLogin() throws Exception {
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void anonymous401CreatesNoSession() throws Exception {
        MvcResult result = mvc.perform(get("/api/me")).andReturn();

        // The API is stateless: the access token is the login, so no request ever creates a server session.
        assertThat(result.getRequest().getSession(false)).isNull();
    }

    @Test
    void csrfTokenCookieIsReadableByTheSpa() throws Exception {
        mvc.perform(get("/api/public/anything"))
                .andExpect(cookie().exists("XSRF-TOKEN"))
                .andExpect(cookie().httpOnly("XSRF-TOKEN", false));
    }
}
