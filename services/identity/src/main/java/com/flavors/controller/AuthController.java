package com.flavors.controller;

import com.flavors.dto.LoginRequest;
import com.flavors.dto.LoginUser;
import com.flavors.dto.MeResponse;
import com.flavors.dto.MessageResponse;
import com.flavors.dto.PasswordResetConfirmRequest;
import com.flavors.dto.PasswordResetRequest;
import com.flavors.enums.Role;
import com.flavors.exception.InvalidRefreshTokenException;
import com.flavors.identity.token.AccessTokens;
import com.flavors.identity.token.AuthCookies;
import com.flavors.identity.token.MfaChallenges;
import com.flavors.identity.token.RefreshTokens;
import com.flavors.identity.token.Sessions;
import com.flavors.mapper.MeMapper;
import com.flavors.platform.security.CurrentUser;
import com.flavors.service.AuthService;
import com.flavors.service.PasswordResetService;
import com.flavors.service.impl.AdminMfaService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Login, logout, token refresh and password reset. Where the monolith kept the login in a server session, a
 * successful login now answers with cookies: a 5-minute access token and a rotated refresh token.
 */
@RestController
public class AuthController {

    private static final String RESET_REQUEST_MESSAGE =
            "If an account uses that email, a password-reset link has been sent.";

    private final AuthService authService;
    private final PasswordResetService passwordResetService;
    private final MeMapper mapper;
    private final AdminMfaService adminMfa;
    private final Sessions sessions;
    private final MfaChallenges challenges;
    private final AuthCookies cookies;
    private final RefreshTokens refreshTokens;
    private final AccessTokens accessTokens;

    public AuthController(AuthService authService, PasswordResetService passwordResetService, MeMapper mapper,
                          AdminMfaService adminMfa, Sessions sessions, MfaChallenges challenges,
                          AuthCookies cookies, RefreshTokens refreshTokens, AccessTokens accessTokens) {
        this.authService = authService;
        this.passwordResetService = passwordResetService;
        this.mapper = mapper;
        this.adminMfa = adminMfa;
        this.sessions = sessions;
        this.challenges = challenges;
        this.cookies = cookies;
        this.refreshTokens = refreshTokens;
        this.accessTokens = accessTokens;
    }

    @PostMapping("/api/public/auth/login")
    Object login(@Valid @RequestBody LoginRequest request, HttpServletResponse response) {
        LoginUser user = authService.authenticate(request.email(), request.password());
        if (user.getRole() == Role.ADMIN) {
            // Password verified, but an admin is not logged in until the second factor passes (EEC-75).
            cookies.setChallenge(response, challenges.sign(challenges.start(user.getId(), user.getUsername())));
            return new AdminChallengeResponse(true, adminMfa.enrolled(user.getId()));
        }
        sessions.begin(response, user.getId(), user.getUsername(), user.getRole().name(), false);
        return mapper.toResponse(user.getId(), user.getUsername(), user.getRole());
    }

    public record AdminChallengeResponse(boolean mfaRequired, boolean enrolled) { }

    /**
     * Exchanges the refresh token for a new access token and a new refresh token (the old one is spent).
     * The SPA calls this when an API call answers 401 because the access token expired.
     */
    @PostMapping("/api/auth/refresh")
    MeResponse refresh(HttpServletRequest request, HttpServletResponse response) {
        var rotation = cookies.refreshToken(request).flatMap(refreshTokens::rotate).orElse(null);
        if (rotation == null) {
            cookies.endSession(response);
            throw new InvalidRefreshTokenException();
        }
        var user = rotation.user();
        // An admin keeps the second factor across refreshes only if this login passed it.
        boolean mfa = rotation.mfa() && user.getRole() == Role.ADMIN;
        cookies.startSession(response, accessTokens.issue(user.getId(), user.getEmail(), user.getRole().name(), mfa),
                rotation.next());
        return mapper.toResponse(user.getId(), user.getEmail(), user.getRole());
    }

    @PostMapping("/api/auth/logout")
    MessageResponse logout(@AuthenticationPrincipal CurrentUser user, HttpServletRequest request,
                           HttpServletResponse response) {
        authService.recordLogout(user.id());
        cookies.refreshToken(request).ifPresent(refreshTokens::revokeFamily);
        cookies.endSession(response);
        return new MessageResponse("Logged out.");
    }

    @PostMapping("/api/public/auth/password-reset/request")
    MessageResponse requestReset(@Valid @RequestBody PasswordResetRequest request) {
        passwordResetService.requestReset(request.email());
        return new MessageResponse(RESET_REQUEST_MESSAGE);
    }

    @PostMapping("/api/public/auth/password-reset/confirm")
    MessageResponse resetPassword(@Valid @RequestBody PasswordResetConfirmRequest request,
                                  HttpServletResponse response) {
        // Revokes every login of the user (refresh tokens, access-token deny-list, event to the other services).
        passwordResetService.resetPassword(request.token(), request.password());
        cookies.endSession(response);
        return new MessageResponse("Password changed. You can now log in.");
    }
}
