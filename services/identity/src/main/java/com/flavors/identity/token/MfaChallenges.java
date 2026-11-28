package com.flavors.identity.token;

import com.flavors.identity.IdentityProperties;
import com.flavors.platform.security.PlatformSecurityProperties;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.RSAKey;
import java.time.Clock;
import java.time.Instant;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

/**
 * The state of a password-verified admin on the way to the second factor. The server session that used to
 * hold it is gone, so it travels in an HttpOnly cookie as a token signed with identity's key: user id,
 * start time, failed tries so far and, during first-time enrollment, the encrypted TOTP secret.
 *
 * <p>It is not an access token: it has no {@code role} claim (the platform rejects it everywhere) and
 * carries {@code use=mfa-challenge}, which this class requires. The per-account attempt limit in the
 * database ({@code admin_mfa_attempt}) stays the real brake on guessing, because a client could replay an
 * older cookie to reset the counter held here.
 */
@Component
public class MfaChallenges {

    private static final String USE = "mfa-challenge";

    /**
     * @param createdAt  when the password was verified; the challenge dies {@code challengeTtl} after it
     * @param failures   tries made with this challenge (the controller allows five)
     * @param enrollment the encrypted TOTP secret once enrollment started, else null
     */
    public record Challenge(long userId, String email, Instant createdAt, int failures, String enrollment) {

        public Challenge withFailures(int next) {
            return new Challenge(userId, email, createdAt, next, enrollment);
        }

        public Challenge withEnrollment(String ciphertext, Instant restartedAt) {
            return new Challenge(userId, email, restartedAt, failures, ciphertext);
        }
    }

    private final JwtEncoder encoder;
    private final NimbusJwtDecoder decoder;
    private final IdentityProperties properties;
    private final PlatformSecurityProperties platform;
    private final Clock clock;

    MfaChallenges(JwtEncoder encoder, RSAKey signingKey, IdentityProperties properties,
                  PlatformSecurityProperties platform, Clock clock) throws JOSEException {
        this.encoder = encoder;
        this.properties = properties;
        this.platform = platform;
        this.clock = clock;
        this.decoder = NimbusJwtDecoder.withPublicKey(signingKey.toRSAPublicKey()).build();
        OAuth2TokenValidator<Jwt> useIsChallenge = jwt -> USE.equals(jwt.getClaimAsString("use"))
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new org.springframework.security.oauth2.core.OAuth2Error(
                        "invalid_token", "Not an MFA challenge", null));
        this.decoder.setJwtValidator(new org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(java.time.Duration.ZERO), useIsChallenge));
    }

    public Challenge start(long userId, String email) {
        return new Challenge(userId, email, clock.instant(), 0, null);
    }

    public String sign(Challenge challenge) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .subject(String.valueOf(challenge.userId()))
                .issuedAt(challenge.createdAt())
                .expiresAt(challenge.createdAt().plus(properties.jwt().challengeTtl()))
                .claim("use", USE)
                .claim("email", challenge.email())
                .claim("failures", challenge.failures());
        if (challenge.enrollment() != null) {
            claims.claim("enr", challenge.enrollment());
        }
        if (platform.issuer() != null && !platform.issuer().isBlank()) {
            claims.issuer(platform.issuer());
        }
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(),
                claims.build())).getTokenValue();
    }

    /** @throws IllegalArgumentException when the token is missing, forged, expired or not a challenge */
    public Challenge parse(String token) {
        try {
            Jwt jwt = decoder.decode(token);
            Number failures = jwt.getClaim("failures");
            return new Challenge(Long.parseLong(jwt.getSubject()), jwt.getClaimAsString("email"),
                    jwt.getIssuedAt(), failures == null ? 0 : failures.intValue(), jwt.getClaimAsString("enr"));
        } catch (JwtException | NumberFormatException e) {
            throw new IllegalArgumentException("MFA challenge expired. Please log in again.");
        }
    }
}
