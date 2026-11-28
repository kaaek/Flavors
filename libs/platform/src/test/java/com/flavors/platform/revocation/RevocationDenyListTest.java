package com.flavors.platform.revocation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

class RevocationDenyListTest {

    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");
    private final RevocationDenyList list = new RevocationDenyList(Duration.ofMinutes(10),
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void refusesTokensIssuedAtOrBeforeTheRevocationAndAcceptsLaterOnes() {
        list.revokeSessions(7, NOW);

        assertThat(list.isRevoked(7, NOW.minusSeconds(30))).isTrue();
        assertThat(list.isRevoked(7, NOW)).isTrue();
        assertThat(list.isRevoked(7, NOW.plusSeconds(1))).isFalse();
    }

    @Test
    void otherUsersAreNotAffected() {
        list.revokeSessions(7, NOW);

        assertThat(list.isRevoked(8, NOW.minusSeconds(30))).isFalse();
    }

    @Test
    void theLaterRevocationWinsWhateverTheArrivalOrder() {
        list.revokeSessions(7, NOW);
        list.revokeSessions(7, NOW.minusSeconds(60));

        assertThat(list.isRevoked(7, NOW)).isTrue();
    }

    @Test
    void forgetsEntriesOlderThanTheRetention() {
        list.revokeSessions(7, NOW.minus(Duration.ofMinutes(11)));
        list.revokeSessions(8, NOW);

        assertThat(list.size()).isEqualTo(1);
        assertThat(list.isRevoked(7, NOW.minus(Duration.ofMinutes(12)))).isFalse();
    }

    @Test
    void validatorFailsOnlyForARevokedToken() {
        list.revokeSessions(7, NOW);
        Jwt revoked = jwt("7", NOW.minusSeconds(5));
        Jwt fresh = jwt("7", NOW.plusSeconds(5));

        assertThat(list.validate(revoked).hasErrors()).isTrue();
        assertThat(list.validate(fresh).hasErrors()).isFalse();
    }

    @Test
    void aTokenWithoutIssueTimeOfARevokedUserIsRefused() {
        list.revokeSessions(7, NOW);

        assertThat(list.validate(jwt("7", null)).hasErrors()).isTrue();
    }

    private static Jwt jwt(String subject, Instant issuedAt) {
        Jwt.Builder builder = Jwt.withTokenValue("t").header("alg", "RS256").subject(subject)
                .claim("role", "BRAND");
        if (issuedAt != null) {
            builder.issuedAt(issuedAt).expiresAt(issuedAt.plusSeconds(300));
        } else {
            builder.expiresAt(NOW.plusSeconds(300));
        }
        return builder.build();
    }
}
