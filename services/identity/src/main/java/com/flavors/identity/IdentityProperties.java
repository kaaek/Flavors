package com.flavors.identity;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code flavors.identity.*}: how identity signs and hands out tokens.
 *
 * @param jwt      signing key and token lifetimes
 * @param cookies  how the browser cookies are set
 * @param internal the internal user API (registration calls it)
 * @param pending  registrations that never finished
 */
@ConfigurationProperties("flavors.identity")
public record IdentityProperties(Jwt jwt, Cookies cookies, Internal internal, Pending pending) {

    public IdentityProperties {
        jwt = jwt == null ? new Jwt(null, null, null, null, null) : jwt;
        cookies = cookies == null ? new Cookies(null, null, null) : cookies;
        internal = internal == null ? new Internal(null) : internal;
        pending = pending == null ? new Pending(null) : pending;
    }

    /**
     * @param privateKey        RSA private key, PKCS#8 PEM (or just its base64 body). Required in production:
     *                          every replica must share it, and the public half is published at
     *                          {@code /.well-known/jwks.json}
     * @param generateIfMissing with no key configured, generate a throw-away one at startup (dev only: every
     *                          restart then logs everyone out). Without it a missing key fails startup
     * @param accessTtl         access-token lifetime (5 minutes)
     * @param refreshTtl        refresh-token lifetime
     * @param challengeTtl      how long a password-verified admin has to finish the second factor
     */
    public record Jwt(String privateKey, Boolean generateIfMissing, Duration accessTtl, Duration refreshTtl,
                      Duration challengeTtl) {

        public Jwt {
            generateIfMissing = generateIfMissing != null && generateIfMissing;
            accessTtl = accessTtl == null ? Duration.ofMinutes(5) : accessTtl;
            refreshTtl = refreshTtl == null ? Duration.ofDays(7) : refreshTtl;
            challengeTtl = challengeTtl == null ? Duration.ofMinutes(5) : challengeTtl;
        }
    }

    /**
     * @param secure        the {@code Secure} attribute; only turn it off for plain-http local development
     * @param refreshName   the refresh-token cookie
     * @param challengeName the cookie that carries a password-verified admin to the second-factor step
     */
    public record Cookies(Boolean secure, String refreshName, String challengeName) {

        public Cookies {
            secure = secure == null || secure;
            refreshName = refreshName == null || refreshName.isBlank() ? "flavors_refresh" : refreshName;
            challengeName = challengeName == null || challengeName.isBlank() ? "flavors_mfa_challenge" : challengeName;
        }
    }

    /** @param key shared secret the caller of {@code /internal/**} sends; blank disables the internal API */
    public record Internal(String key) {

        public Internal {
            key = key == null ? "" : key;
        }
    }

    /** @param ttl a {@code PENDING_PROFILE} user older than this is removed by the sweeper */
    public record Pending(Duration ttl) {

        public Pending {
            ttl = ttl == null ? Duration.ofMinutes(15) : ttl;
        }
    }
}
