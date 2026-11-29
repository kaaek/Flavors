package com.flavors.identity.token;

import com.flavors.entity.AppUser;
import com.flavors.entity.RefreshToken;
import com.flavors.enums.UserStatus;
import com.flavors.exception.SuspendedAccountException;
import com.flavors.identity.IdentityProperties;
import com.flavors.platform.audit.AuditLogger;
import com.flavors.repository.AppUserRepository;
import com.flavors.repository.RefreshTokenRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Opaque, rotated refresh tokens. The browser holds the raw value in an HttpOnly cookie; the database only
 * ever sees its hash, so a database leak cannot be used to log in.
 *
 * <ul>
 *   <li>{@link #start}: a login starts a new family.</li>
 *   <li>{@link #rotate}: one use, then the token is spent and a fresh one in the same family replaces it. A
 *       spent token presented again means it was copied: the whole family (every device that descends from
 *       that login) is revoked.</li>
 *   <li>{@link #revokeFamily} (logout) and {@link #revokeAll} (suspension, password reset).</li>
 * </ul>
 */
@Service
public class RefreshTokens {

    private final RefreshTokenRepository tokens;
    private final AppUserRepository users;
    private final AuditLogger audit;
    private final IdentityProperties properties;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    RefreshTokens(RefreshTokenRepository tokens, AppUserRepository users, AuditLogger audit,
                  IdentityProperties properties, Clock clock) {
        this.tokens = tokens;
        this.users = users;
        this.audit = audit;
        this.properties = properties;
        this.clock = clock;
    }

    /** The raw value (for the cookie) and when it expires. */
    public record Issued(String value, Instant expiresAt, UUID familyId) {
    }

    /** What a successful rotation hands back: the account, whether the session had passed MFA, the next token. */
    public record Rotation(AppUser user, boolean mfa, Issued next, Instant authenticatedAt) {
    }

    @Transactional
    public Issued start(long userId, boolean mfa) {
        if (users.findByIdForSession(userId).filter(user -> user.getStatus() == UserStatus.ACTIVE).isEmpty()) {
            throw new SuspendedAccountException();
        }
        return issue(userId, UUID.randomUUID(), mfa);
    }

    /** @return the next token, or empty when the presented one is unknown, spent, revoked or expired */
    @Transactional
    public Optional<Rotation> rotate(String rawToken) {
        String tokenHash = hash(rawToken);
        // Use the same lock order as suspension so a rotation finishes before revocation or sees SUSPENDED.
        AppUser user = tokens.findUserIdByTokenHash(tokenHash).flatMap(users::findByIdForSession).orElse(null);
        if (user == null) {
            return Optional.empty();
        }
        Optional<RefreshToken> found = tokens.findByTokenHashForUpdate(tokenHash);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        RefreshToken token = found.get();
        Instant now = clock.instant();
        if (token.getRotatedAt() != null) {
            // Spent already: someone is replaying a copied token. Cut the whole family off.
            tokens.revokeFamily(token.getFamilyId(), now);
            audit.record("REFRESH_TOKEN_REUSE", "app_user", token.getUserId(),
                    Map.of("familyId", token.getFamilyId().toString()));
            return Optional.empty();
        }
        if (!token.isUsableAt(now)) {
            return Optional.empty();
        }
        if (user.getStatus() != UserStatus.ACTIVE) {
            tokens.revokeFamily(token.getFamilyId(), now);
            return Optional.empty();
        }
        token.markRotated(now);
        return Optional.of(new Rotation(user, token.isMfa(),
                issue(token.getUserId(), token.getFamilyId(), token.isMfa()), now));
    }

    /** Logout: this login's refresh tokens stop working; the user's other logins are untouched. */
    @Transactional
    public Optional<Long> revokeFamily(String rawToken) {
        return tokens.findByTokenHashForUpdate(hash(rawToken)).map(token -> {
            tokens.revokeFamily(token.getFamilyId(), clock.instant());
            return token.getUserId();
        });
    }

    /** Suspension and password reset: every login of the user ends at its next refresh. */
    @Transactional
    public int revokeAll(long userId) {
        return tokens.revokeAllForUser(userId, clock.instant());
    }

    private Issued issue(long userId, UUID familyId, boolean mfa) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant now = clock.instant();
        Instant expires = now.plus(properties.jwt().refreshTtl());
        tokens.save(new RefreshToken(userId, familyId, hash(raw), mfa, now, expires));
        return new Issued(raw, expires, familyId);
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
