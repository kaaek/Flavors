package com.flavors.platform.security;

import com.flavors.platform.revocation.RevocationDenyList;
import java.util.ArrayList;
import java.util.List;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/** Builds the JWT decoder (JWKS-based) and the claims-to-{@link CurrentUser} converter. */
public final class PlatformJwt {

    private PlatformJwt() {
    }

    /** Validates signature against identity's JWKS, expiry, optional issuer, and the Flavors claims. */
    public static JwtDecoder decoder(PlatformSecurityProperties properties) {
        return decoder(properties, null);
    }

    /** Same, and also refuses logins on the deny-list (a suspended user, a reset password). */
    public static JwtDecoder decoder(PlatformSecurityProperties properties, RevocationDenyList denyList) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(properties.jwksUri())
                .jwsAlgorithm(org.springframework.security.oauth2.jose.jws.SignatureAlgorithm.RS256)
                .build();
        decoder.setJwtValidator(validator(properties, denyList));
        return decoder;
    }

    /**
     * Everything checked after the signature: expiry, optional issuer, the Flavors claims and the deny-list.
     * Identity builds its own decoder from its own public key and reuses this.
     *
     * @param denyList may be null
     */
    public static OAuth2TokenValidator<Jwt> validator(PlatformSecurityProperties properties,
                                                      RevocationDenyList denyList) {
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
        if (properties.issuer() != null && !properties.issuer().isBlank()) {
            validators.add(JwtValidators.createDefaultWithIssuer(properties.issuer()));
        } else {
            validators.add(JwtValidators.createDefault());
        }
        validators.add(PlatformJwt::validateFlavorsClaims);
        if (denyList != null) {
            validators.add(denyList::validate);
        }
        return new DelegatingOAuth2TokenValidator<>(validators);
    }

    /** {@code sub} must be a user id and {@code role} one of the known roles; anything else is not ours. */
    static OAuth2TokenValidatorResult validateFlavorsClaims(Jwt jwt) {
        try {
            CurrentUser.fromJwt(jwt);
            return OAuth2TokenValidatorResult.success();
        } catch (RuntimeException e) {
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token",
                    "The token needs a numeric sub and a known role claim", null));
        }
    }

    public static Converter<Jwt, AbstractAuthenticationToken> converter() {
        return jwt -> new CurrentUserAuthentication(CurrentUser.fromJwt(jwt), jwt);
    }
}
