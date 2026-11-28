package com.flavors.controller;

import com.flavors.dto.MeResponse;
import com.flavors.enums.Role;
import com.flavors.identity.token.AuthCookies;
import com.flavors.identity.token.MfaChallenges;
import com.flavors.identity.token.MfaChallenges.Challenge;
import com.flavors.identity.token.Sessions;
import com.flavors.mapper.MeMapper;
import com.flavors.service.impl.AdminMfaService;
import com.flavors.service.impl.AdminTotp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.time.Clock;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * EEC-75: only a password-verified admin can reach these public paths. The "pending admin" state used to live
 * in the HTTP session; it now travels in a short-lived signed challenge cookie ({@link MfaChallenges}), and
 * finishing the second factor starts the real session with the {@code mfa} claim set.
 */
@RestController
@Validated
public class AdminMfaController {
    private static final int MAX_ATTEMPTS = 5;

    public record MfaCode(@NotBlank String code) { }
    public record RecoveryCode(@NotBlank String recoveryCode) { }
    public record Enrollment(String manualKey, String otpauthUri) { }
    public record EnrollmentComplete(MeResponse user, List<String> recoveryCodes) { }

    private final AdminMfaService mfa;
    private final AdminTotp totp;
    private final MeMapper mapper;
    private final MfaChallenges challenges;
    private final AuthCookies cookies;
    private final Sessions sessions;
    private final Clock clock;

    public AdminMfaController(AdminMfaService mfa, AdminTotp totp, MeMapper mapper, MfaChallenges challenges,
                              AuthCookies cookies, Sessions sessions, Clock clock) {
        this.mfa = mfa; this.totp = totp; this.mapper = mapper; this.challenges = challenges;
        this.cookies = cookies; this.sessions = sessions; this.clock = clock;
    }

    @PostMapping("/api/public/auth/mfa/enroll/start")
    ResponseEntity<Enrollment> start(HttpServletRequest request, HttpServletResponse response) {
        Challenge pending = validPending(request, response);
        if (mfa.enrolled(pending.userId())) throw new IllegalStateException("MFA is already enrolled");
        String secret;
        if (pending.enrollment() != null) {
            // Reopening setup must not rotate the key or extend the enrollment deadline.
            secret = totp.decrypt(pending.enrollment());
        } else {
            // Give first-time enrollment its own five-minute window, starting now.
            // Only the first start extends the password-verified challenge; repeated
            // requests cannot keep extending it indefinitely.
            secret = mfa.createEnrollmentSecret();
            cookies.setChallenge(response, challenges.sign(pending.withEnrollment(totp.encrypt(secret), clock.instant())));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Enrollment(mfa.manualKey(secret), mfa.provisioningUri(pending.email(), secret)));
    }

    @PostMapping("/api/public/auth/mfa/enroll/confirm")
    ResponseEntity<EnrollmentComplete> confirm(@Valid @RequestBody MfaCode input,
            HttpServletRequest request, HttpServletResponse response) {
        Challenge pending = validPending(request, response);
        if (pending.enrollment() == null) throw new IllegalArgumentException("Start enrollment first");
        // Count attempts BEFORE verification; successful enrollment clears the account limiter.
        failBudget(response, pending);
        String secret = totp.decrypt(pending.enrollment());
        List<String> recoveryCodes = mfa.enroll(pending.userId(), secret, input.code());
        MeResponse admin = complete(response, pending);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new EnrollmentComplete(admin, recoveryCodes));
    }

    @PostMapping("/api/public/auth/mfa/verify")
    MeResponse verify(@Valid @RequestBody MfaCode input, HttpServletRequest request, HttpServletResponse response) {
        Challenge pending = validPending(request, response);
        if (!mfa.enrolled(pending.userId())) throw new IllegalArgumentException("Enroll an authenticator first");
        failBudget(response, pending);
        if (!mfa.verifyTotp(pending.userId(), input.code())) throw new IllegalArgumentException("Invalid authentication code");
        return complete(response, pending);
    }

    @PostMapping("/api/public/auth/mfa/recovery")
    MeResponse recovery(@Valid @RequestBody RecoveryCode input, HttpServletRequest request,
            HttpServletResponse response) {
        Challenge pending = validPending(request, response);
        if (!mfa.enrolled(pending.userId())) throw new IllegalArgumentException("MFA is not enrolled");
        failBudget(response, pending);
        if (!mfa.verifyRecovery(pending.userId(), input.recoveryCode())) throw new IllegalArgumentException("Invalid recovery code");
        return complete(response, pending);
    }

    private Challenge validPending(HttpServletRequest request, HttpServletResponse response) {
        Challenge pending;
        try {
            pending = cookies.challenge(request).map(challenges::parse)
                    .orElseThrow(() -> new IllegalArgumentException("MFA challenge expired. Please log in again."));
        } catch (IllegalArgumentException e) {
            cookies.clearChallenge(response);
            throw e;
        }
        if (pending.failures() >= MAX_ATTEMPTS) {
            cookies.clearChallenge(response);
            throw new IllegalArgumentException("MFA challenge expired. Please log in again.");
        }
        mfa.checkAdmin(pending.userId());
        return pending;
    }

    private void failBudget(HttpServletResponse response, Challenge pending) {
        // Failures count even if the following verification call throws: the updated cookie is already on the
        // response when the exception handler writes its answer.
        if (!mfa.allowAttempt(pending.userId())) {
            cookies.clearChallenge(response);
            throw new IllegalArgumentException("Too many attempts. Please try again later.");
        }
        cookies.setChallenge(response, challenges.sign(pending.withFailures(pending.failures() + 1)));
    }

    private MeResponse complete(HttpServletResponse response, Challenge pending) {
        var user = mfa.checkAdmin(pending.userId());
        // The real login starts here: cookies with mfa=true, and the challenge cookie is cleared.
        sessions.begin(response, user.getId(), user.getEmail(), Role.ADMIN.name(), true);
        return mapper.toResponse(user.getId(), user.getEmail(), user.getRole());
    }
}
