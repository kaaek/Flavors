package com.flavors.identity.token;

import com.flavors.identity.IdentityProperties;
import com.flavors.platform.security.PlatformSecurityProperties;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * Every cookie identity sets: HttpOnly (JavaScript cannot steal a token), Secure and SameSite=Lax.
 *
 * <ul>
 *   <li>access token: sent to every API path, lives as long as the token (5 minutes);</li>
 *   <li>refresh token: only sent to {@code /api/auth/**} (refresh and logout), so no other service ever
 *       receives it;</li>
 *   <li>MFA challenge: only sent to the second-factor endpoints.</li>
 * </ul>
 */
@Component
public class AuthCookies {

    static final String REFRESH_PATH = "/api/auth";
    static final String CHALLENGE_PATH = "/api/public/auth/mfa";

    private final IdentityProperties properties;
    private final String accessName;

    AuthCookies(IdentityProperties properties, PlatformSecurityProperties platform) {
        this.properties = properties;
        this.accessName = platform.accessCookieName();
    }

    public void startSession(HttpServletResponse response, AccessTokens.IssuedToken access,
                             RefreshTokens.Issued refresh) {
        add(response, accessName, access.value(), "/", properties.jwt().accessTtl());
        add(response, properties.cookies().refreshName(), refresh.value(), REFRESH_PATH,
                properties.jwt().refreshTtl());
        clear(response, properties.cookies().challengeName(), CHALLENGE_PATH);
    }

    /** Logout, or a refresh that failed: the browser forgets every login cookie. */
    public void endSession(HttpServletResponse response) {
        clear(response, accessName, "/");
        clear(response, properties.cookies().refreshName(), REFRESH_PATH);
        clear(response, properties.cookies().challengeName(), CHALLENGE_PATH);
    }

    public void setChallenge(HttpServletResponse response, String value) {
        add(response, properties.cookies().challengeName(), value, CHALLENGE_PATH, properties.jwt().challengeTtl());
    }

    public void clearChallenge(HttpServletResponse response) {
        clear(response, properties.cookies().challengeName(), CHALLENGE_PATH);
    }

    public Optional<String> refreshToken(HttpServletRequest request) {
        return read(request, properties.cookies().refreshName());
    }

    public Optional<String> challenge(HttpServletRequest request) {
        return read(request, properties.cookies().challengeName());
    }

    private static Optional<String> read(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return Optional.empty();
        }
        for (Cookie cookie : cookies) {
            if (cookie.getName().equals(name) && !cookie.getValue().isBlank()) {
                return Optional.of(cookie.getValue());
            }
        }
        return Optional.empty();
    }

    private void add(HttpServletResponse response, String name, String value, String path, Duration maxAge) {
        response.addHeader(HttpHeaders.SET_COOKIE, base(name, value, path).maxAge(maxAge).build().toString());
    }

    private void clear(HttpServletResponse response, String name, String path) {
        response.addHeader(HttpHeaders.SET_COOKIE, base(name, "", path).maxAge(Duration.ZERO).build().toString());
    }

    private ResponseCookie.ResponseCookieBuilder base(String name, String value, String path) {
        return ResponseCookie.from(name, value)
                .httpOnly(true)
                .secure(properties.cookies().secure())
                .sameSite("Lax")
                .path(path);
    }
}
