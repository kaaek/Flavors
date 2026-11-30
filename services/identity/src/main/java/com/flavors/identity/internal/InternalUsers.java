package com.flavors.identity.internal;

import com.flavors.contracts.events.v1.UserStatusChangedV1;
import com.flavors.contracts.internal.v1.InternalUsersV1;
import com.flavors.entity.AppUser;
import com.flavors.enums.Role;
import com.flavors.enums.UserStatus;
import com.flavors.exception.DuplicateEmailException;
import com.flavors.platform.audit.AuditLogger;
import com.flavors.platform.idempotency.IdempotencyService;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.platform.web.ProblemException;
import com.flavors.repository.AppUserRepository;
import java.time.Clock;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Identity's side of registration (plan section 1.3): create the account as {@code PENDING_PROFILE}, let the
 * profile service create its rows, then activate; if anything fails, delete the pending account. A sweeper
 * removes the ones nobody finished.
 */
@Service
class InternalUsers {

    private final AppUserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final AuditLogger audit;
    private final IdempotencyService idempotency;
    private final OutboxWriter outbox;
    private final Clock clock;

    InternalUsers(AppUserRepository users, PasswordEncoder passwordEncoder, AuditLogger audit,
                  IdempotencyService idempotency, OutboxWriter outbox, Clock clock) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.clock = clock;
    }

    /**
     * @param idempotencyKey when present, a retried call with the same key and email returns the first answer
     *                       instead of creating a second account (the password is not part of the fingerprint)
     */
    @Transactional
    InternalUsersV1.User createPending(InternalUsersV1.CreateRequest request, String idempotencyKey) {
        Role role = role(request.role());
        if (request.email() == null || request.email().isBlank() || request.password() == null
                || request.password().isBlank()) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "Email and password are required.");
        }
        String email = request.email().trim();
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return create(email, request.password(), role);
        }
        return idempotency.execute("create-user", idempotencyKey.trim(), email.toLowerCase() + "|" + role,
                () -> create(email, request.password(), role), InternalUsersV1.User.class);
    }

    private InternalUsersV1.User create(String email, String password, Role role) {
        if (users.findByEmailIgnoreCase(email).isPresent()) {
            throw new DuplicateEmailException();
        }
        AppUser user;
        try {
            user = users.saveAndFlush(AppUser.pending(email, passwordEncoder.encode(password), role));
        } catch (DataIntegrityViolationException exception) {
            // The case-insensitive unique email index also protects concurrent registrations.
            throw new DuplicateEmailException();
        }
        audit.record("USER_CREATED_PENDING", "app_user", user.getId(), Map.of("role", role.name()));
        return toDto(user);
    }

    @Transactional
    InternalUsersV1.User activate(long id) {
        AppUser user = users.findById(id)
                .orElseThrow(() -> new ProblemException(HttpStatus.NOT_FOUND, "No such user."));
        if (user.getStatus() == UserStatus.SUSPENDED) {
            throw new ProblemException(HttpStatus.CONFLICT, "A suspended user cannot be activated.");
        }
        if (user.getStatus() == UserStatus.PENDING_PROFILE) {
            user.activate();
            users.saveAndFlush(user);
            audit.record("USER_ACTIVATED", "app_user", user.getId());
            outbox.write(UserStatusChangedV1.TYPE, UserStatusChangedV1.VERSION, "user",
                    String.valueOf(user.getId()), null,
                    new UserStatusChangedV1(user.getId(), UserStatus.ACTIVE.name(), clock.instant(),
                            user.getEmail()));
        }
        return toDto(user);
    }

    /** Only while still pending: a real account is never deleted through this call. Unknown ids are a no-op. */
    @Transactional
    void deletePending(long id) {
        AppUser user = users.findById(id).orElse(null);
        if (user == null) {
            return;
        }
        if (user.getStatus() != UserStatus.PENDING_PROFILE) {
            throw new ProblemException(HttpStatus.CONFLICT, "Only a pending registration can be deleted.");
        }
        users.delete(user);
        users.flush();
        audit.record("USER_PENDING_DELETED", "app_user", null, Map.of("userId", id));
    }

    private static Role role(String value) {
        try {
            Role role = Role.valueOf(value);
            if (role == Role.ADMIN) {
                throw new IllegalArgumentException();
            }
            return role;
        } catch (RuntimeException e) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "The role must be CREATOR or BRAND.");
        }
    }

    private static InternalUsersV1.User toDto(AppUser user) {
        return new InternalUsersV1.User(user.getId(), user.getEmail(), user.getRole().name(),
                user.getStatus().name());
    }
}
