package com.flavors.service.impl;

import com.flavors.contracts.events.v1.UserStatusChangedV1;
import com.flavors.dto.AdminUserPage;
import com.flavors.dto.AdminUserResponse;
import com.flavors.dto.AdminUserSearch;
import com.flavors.entity.AppUser;
import com.flavors.enums.Role;
import com.flavors.enums.UserStatus;
import com.flavors.platform.audit.AuditLogger;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.platform.web.ProblemException;
import com.flavors.repository.AppUserRepository;
import com.flavors.service.UserSessionService;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdminUserService {

    private final AppUserRepository users;
    private final UserSessionService sessions;
    private final AuditLogger audit;
    private final OutboxWriter outbox;
    private final Clock clock;

    public AdminUserService(AppUserRepository users, UserSessionService sessions, AuditLogger audit,
                            OutboxWriter outbox, Clock clock) {
        this.users = users;
        this.sessions = sessions;
        this.audit = audit;
        this.outbox = outbox;
        this.clock = clock;
    }

    /** FR-F21.1: every account with its role and status, sorted by email, narrowed by the optional filters. */
    @Transactional(readOnly = true)
    public AdminUserPage list(AdminUserSearch search) {
        Specification<AppUser> filter = Specification.unrestricted();
        if (search.q() != null) {
            String pattern = "%" + escapeLike(search.q().toLowerCase(Locale.ROOT)) + "%";
            filter = filter.and((user, query, cb) -> cb.like(cb.lower(user.get("email")), pattern, '\\'));
        }
        if (search.role() != null) {
            filter = filter.and((user, query, cb) -> cb.equal(user.get("role"), search.role()));
        }
        if (search.status() != null) {
            filter = filter.and((user, query, cb) -> cb.equal(user.get("status"), search.status()));
        }
        Page<AppUser> found = users.findAll(filter,
                PageRequest.of(search.page(), search.size(), Sort.by("email", "id")));
        return new AdminUserPage(found.map(AdminUserService::toResponse).getContent(), search.page(), search.size(),
                found.getTotalElements());
    }

    @Transactional
    public AdminUserResponse suspend(long adminId, long userId, String reason) {
        if (adminId == userId) {
            throw new ProblemException(HttpStatus.FORBIDDEN, "You cannot suspend your own account.");
        }
        AppUser user = users.findById(userId).orElseThrow(AdminUserService::notFound);
        if (user.getRole() == Role.ADMIN) {
            throw new ProblemException(HttpStatus.FORBIDDEN, "Admin accounts cannot be suspended.");
        }
        if (user.getStatus() == UserStatus.PENDING_PROFILE) {
            throw new ProblemException(HttpStatus.CONFLICT, "This registration is incomplete.");
        }

        Instant now = clock.instant();
        // Only the request that changes the row writes the audit and events, including on concurrent retries.
        if (users.changeStatus(userId, UserStatus.ACTIVE, UserStatus.SUSPENDED, now) == 0) {
            throw new ProblemException(HttpStatus.CONFLICT, "This account is already suspended.");
        }
        audit.record("USER_SUSPENDED", "app_user", userId, Map.of("reason", reason.strip()));
        outbox.write(UserStatusChangedV1.TYPE, UserStatusChangedV1.VERSION, "user", String.valueOf(userId),
                null, new UserStatusChangedV1(userId, UserStatus.SUSPENDED.name(), now, user.getEmail()));
        sessions.revokeAll(userId, "SUSPENDED");
        return new AdminUserResponse(userId, user.getEmail(), user.getRole(), UserStatus.SUSPENDED);
    }

    private static AdminUserResponse toResponse(AppUser user) {
        return new AdminUserResponse(user.getId(), user.getEmail(), user.getRole(), user.getStatus());
    }

    /** A typed % or _ is matched literally, not as a wildcard. */
    private static String escapeLike(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static ProblemException notFound() {
        return new ProblemException(HttpStatus.NOT_FOUND, "No account found for that user.");
    }
}
