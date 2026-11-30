package com.flavors.identity.token;

import com.flavors.identity.IdentityProperties;
import com.flavors.platform.security.CurrentUser;
import com.flavors.platform.security.PlatformSecurityProperties;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Component;

/**
 * Signs the short-lived access token: claims {@code sub} (user id), {@code role} and {@code mfa}, plus the
 * {@code email} (shown as the actor in audit rows). Every service reads these through the platform's
 * {@link CurrentUser}.
 */
@Component
public class AccessTokens {

    private final JwtEncoder encoder;
    private final IdentityProperties properties;
    private final PlatformSecurityProperties platform;
    private final Clock clock;

    AccessTokens(JwtEncoder encoder, IdentityProperties properties, PlatformSecurityProperties platform,
                 Clock clock) {
        this.encoder = encoder;
        this.properties = properties;
        this.platform = platform;
        this.clock = clock;
    }

    /** @param mfa true only for an admin who passed the second factor; it becomes {@code ROLE_ADMIN_MFA} */
    public IssuedToken issue(long userId, String email, String role, boolean mfa) {
        return issue(userId, email, role, mfa, clock.instant());
    }

    public IssuedToken issue(long userId, String email, String role, boolean mfa, Instant authenticatedAt) {
        Instant expires = authenticatedAt.plus(properties.jwt().accessTtl());
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .subject(String.valueOf(userId))
                .issuedAt(authenticatedAt)
                .expiresAt(expires)
                .id(UUID.randomUUID().toString())
                .claim(CurrentUser.CLAIM_ROLE, role)
                .claim(CurrentUser.CLAIM_MFA, mfa)
                .claim(CurrentUser.CLAIM_EMAIL, email);
        if (platform.issuer() != null && !platform.issuer().isBlank()) {
            claims.issuer(platform.issuer());
        }
        String value = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).build(), claims.build())).getTokenValue();
        return new IssuedToken(value, expires);
    }

    public record IssuedToken(String value, Instant expiresAt) {
    }
}
