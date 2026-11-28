package com.flavors.identity.token;

import com.flavors.identity.IdentityProperties;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.SecurityContext;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import com.flavors.platform.revocation.RevocationDenyList;
import com.flavors.platform.security.PlatformJwt;
import com.flavors.platform.security.PlatformSecurityProperties;

/**
 * The RS256 key pair identity signs access tokens with, and the encoder/decoder built on it. The public
 * half is what {@link JwksController} publishes for every other service.
 *
 * <p>Identity validates its own tokens with its own public key instead of calling its own JWKS URL over
 * HTTP; the validation rules (expiry, issuer, claims, deny-list) are the platform's, so all services judge
 * a token the same way.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(IdentityProperties.class)
class SigningKeys {

    private static final Logger log = LoggerFactory.getLogger(SigningKeys.class);

    @Bean
    RSAKey signingKey(IdentityProperties properties) throws Exception {
        IdentityProperties.Jwt jwt = properties.jwt();
        RSAPrivateCrtKey privateKey;
        RSAPublicKey publicKey;
        if (jwt.privateKey() != null && !jwt.privateKey().isBlank()) {
            privateKey = parsePrivateKey(jwt.privateKey());
            publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                    new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
        } else if (jwt.generateIfMissing()) {
            log.warn("No signing key configured (flavors.identity.jwt.private-key): generated a throw-away one. "
                    + "Every restart logs everyone out; never use this in production.");
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            privateKey = (RSAPrivateCrtKey) pair.getPrivate();
            publicKey = (RSAPublicKey) pair.getPublic();
        } else {
            // Like the PG* variables: a missing value fails startup instead of silently using a weak setup.
            throw new IllegalStateException("flavors.identity.jwt.private-key (FLAVORS_JWT_PRIVATE_KEY) is "
                    + "required: an RSA private key in PKCS#8 PEM form");
        }
        return new RSAKey.Builder(publicKey).privateKey(privateKey).keyIDFromThumbprint().build();
    }

    @Bean
    JwtEncoder jwtEncoder(RSAKey signingKey) {
        return new NimbusJwtEncoder(new ImmutableJWKSet<SecurityContext>(new JWKSet(signingKey)));
    }

    /** Identity's own resource-server decoder; the platform's JWKS-URL decoder backs off because this exists. */
    @Bean
    JwtDecoder jwtDecoder(RSAKey signingKey, PlatformSecurityProperties platform, RevocationDenyList denyList)
            throws JOSEException {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(signingKey.toRSAPublicKey()).build();
        decoder.setJwtValidator(PlatformJwt.validator(platform, denyList));
        return decoder;
    }

    static RSAPrivateCrtKey parsePrivateKey(String configured) throws Exception {
        String base64 = configured.replaceAll("-----(BEGIN|END) [A-Z ]*PRIVATE KEY-----", "").replaceAll("\\s", "");
        byte[] der = Base64.getDecoder().decode(base64);
        try {
            return (RSAPrivateCrtKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (ClassCastException | java.security.spec.InvalidKeySpecException e) {
            throw new IllegalStateException("flavors.identity.jwt.private-key must be an RSA private key in "
                    + "PKCS#8 form (a PEM starting with BEGIN PRIVATE KEY)", e);
        }
    }
}
