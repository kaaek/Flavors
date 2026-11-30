package com.flavors.identity.token;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Starts a login: a new refresh-token family plus the first access token, both set as cookies. */
@Service
public class Sessions {

    private final AccessTokens accessTokens;
    private final RefreshTokens refreshTokens;
    private final AuthCookies cookies;

    Sessions(AccessTokens accessTokens, RefreshTokens refreshTokens, AuthCookies cookies) {
        this.accessTokens = accessTokens;
        this.refreshTokens = refreshTokens;
        this.cookies = cookies;
    }

    /** @param mfa true only after an admin passed the second factor */
    @Transactional
    public void begin(HttpServletResponse response, long userId, String email, String role, boolean mfa) {
        var refresh = refreshTokens.start(userId, mfa);
        cookies.startSession(response, accessTokens.issue(userId, email, role, mfa), refresh);
    }
}
