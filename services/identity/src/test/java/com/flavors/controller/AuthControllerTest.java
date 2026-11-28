package com.flavors.controller;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.config.WebSliceConfig;
import com.flavors.dto.LoginUser;
import com.flavors.enums.Role;
import com.flavors.exception.IdentityExceptionHandler;
import com.flavors.identity.IdentitySecurityConfig;
import com.flavors.identity.token.AccessTokens;
import com.flavors.identity.token.AuthCookies;
import com.flavors.identity.token.MfaChallenges;
import com.flavors.identity.token.RefreshTokens;
import com.flavors.identity.token.Sessions;
import com.flavors.platform.security.CurrentUser;
import com.flavors.platform.security.CurrentUserAuthentication;
import org.springframework.security.oauth2.jwt.Jwt;
import com.flavors.exception.InvalidCredentialsException;
import com.flavors.exception.SuspendedAccountException;
import com.flavors.mapper.MeMapper;
import com.flavors.service.AuthService;
import com.flavors.service.PasswordResetService;
import com.flavors.service.impl.AdminMfaService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(AuthController.class)
@Import({IdentitySecurityConfig.class, WebSliceConfig.class, IdentityExceptionHandler.class,
        com.flavors.platform.web.PlatformExceptionHandler.class, MeMapper.class})
class AuthControllerTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    AuthService authService;

    @MockitoBean
    PasswordResetService passwordResetService;

    @MockitoBean
    AdminMfaService adminMfa;

    // The token machinery has its own tests (AuthFlowIT); here only the HTTP contract of the controller is checked.
    @MockitoBean
    Sessions sessions;

    @MockitoBean
    MfaChallenges challenges;

    @MockitoBean
    AuthCookies cookies;

    @MockitoBean
    RefreshTokens refreshTokens;

    @MockitoBean
    AccessTokens accessTokens;

    @Test
    void adminPasswordRequiresMfaInsteadOfReturningAdminSession() throws Exception {
        when(authService.authenticate("admin@example.com", "right-password"))
                .thenReturn(new LoginUser(99, "admin@example.com", Role.ADMIN, null, true));
        when(adminMfa.enrolled(99)).thenReturn(true);

        mvc.perform(post("/api/public/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"admin@example.com","password":"right-password"}
                                """)
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mfaRequired").value(true))
                .andExpect(jsonPath("$.enrolled").value(true))
                .andExpect(jsonPath("$.role").doesNotExist());
    }

    @Test
    void successfulBrandLoginReturnsTheRole() throws Exception {
        when(authService.authenticate("karim@example.com", "right-password"))
                .thenReturn(new LoginUser(7, "karim@example.com", Role.BRAND, null, true));

        mvc.perform(post("/api/public/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"karim@example.com","password":"right-password"}
                                """)
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(7))
                .andExpect(jsonPath("$.role").value("BRAND"));

        // The login is carried by cookies (access + refresh token), not by a server session.
        verify(sessions).begin(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(7L),
                org.mockito.ArgumentMatchers.eq("karim@example.com"), org.mockito.ArgumentMatchers.eq("BRAND"),
                org.mockito.ArgumentMatchers.eq(false));
    }

    @Test
    void wrongCredentialsReturnOneGenericMessage() throws Exception {
        when(authService.authenticate(anyString(), anyString())).thenThrow(new InvalidCredentialsException());

        mvc.perform(post("/api/public/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"karim@example.com","password":"wrong"}
                                """)
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("The email or password is incorrect."));
    }

    @Test
    void suspendedAccountIsExplained() throws Exception {
        when(authService.authenticate(anyString(), anyString())).thenThrow(new SuspendedAccountException());

        mvc.perform(post("/api/public/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"karim@example.com","password":"right-password"}
                                """)
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("This account is suspended."));
    }

    @Test
    void logoutNeedsLoginAndEndsTheSession() throws Exception {
        CurrentUser karim = new CurrentUser(7, "karim@example.com", com.flavors.platform.security.Role.BRAND, false);
        Jwt token = Jwt.withTokenValue("t").header("alg", "RS256").subject("7").claim("role", "BRAND").build();

        mvc.perform(post("/api/auth/logout")
                        .with(authentication(new CurrentUserAuthentication(karim, token)))
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Logged out."));

        verify(authService).recordLogout(7L);
        verify(cookies).endSession(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void resetRequestAlwaysReturnsTheGenericMessage() throws Exception {
        mvc.perform(post("/api/public/auth/password-reset/request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"nobody@example.com"}
                                """)
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value(
                        "If an account uses that email, a password-reset link has been sent."));

        verify(passwordResetService).requestReset("nobody@example.com");
    }

    @Test
    void resetConfirmationChangesThePassword() throws Exception {
        mvc.perform(post("/api/public/auth/password-reset/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"token":"one-time-token","password":"new-password"}
                                """)
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Password changed. You can now log in."));

        verify(passwordResetService).resetPassword("one-time-token", "new-password");
        // Every cookie of this browser is dropped along with the server-side revocation.
        verify(cookies).endSession(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void resetConfirmationUsesTheRegistrationPasswordLengthRules() throws Exception {
        mvc.perform(post("/api/public/auth/password-reset/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"token":"one-time-token","password":"short"}
                                """)
                        .cookie(new Cookie("XSRF-TOKEN", "token"))
                        .header("X-XSRF-TOKEN", "token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.password").value(
                        "Password must be between 8 and 72 characters."));

        verifyNoInteractions(passwordResetService);
    }
}