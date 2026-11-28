package com.flavors.platform.security;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CookieTokenFilterTest {

    private final CookieTokenFilter filter = new CookieTokenFilter("flavors_access");

    @Test
    void presentsTheCookieAsABearerHeader() throws Exception {
        assertThat(authorizationSeenBy(request("/api/me", new Cookie("flavors_access", "abc")))).isEqualTo("Bearer abc");
    }

    @Test
    void anExplicitHeaderWins() throws Exception {
        MockHttpServletRequest request = request("/api/me", new Cookie("flavors_access", "abc"));
        request.addHeader("Authorization", "Bearer service");

        assertThat(authorizationSeenBy(request)).isEqualTo("Bearer service");
    }

    @Test
    void publicPathsAndTheRefreshCallNeverSeeAStaleCookie() throws Exception {
        Cookie stale = new Cookie("flavors_access", "expired");

        assertThat(authorizationSeenBy(request("/api/public/auth/login", stale))).isNull();
        assertThat(authorizationSeenBy(request("/api/auth/refresh", stale))).isNull();
        assertThat(authorizationSeenBy(request("/api/auth/logout", stale))).isNull();
    }

    private static MockHttpServletRequest request(String path, Cookie cookie) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setCookies(cookie);
        return request;
    }

    private String authorizationSeenBy(MockHttpServletRequest request) throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        filter.doFilter(request, new MockHttpServletResponse(),
                (req, res) -> seen.set(((HttpServletRequest) req).getHeader("Authorization")));
        return seen.get();
    }
}
