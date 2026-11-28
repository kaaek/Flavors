package com.flavors.dto;

import com.flavors.enums.Role;
import java.io.Serial;
import java.util.Collection;
import java.util.List;
import org.springframework.security.core.CredentialsContainer;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/**
 * The logged-in user. Controllers get it with {@code @AuthenticationPrincipal CurrentUser user}.
 *
 * <p>It is rebuilt from the claims of the access token that the identity service issued ({@code sub},
 * {@code email}, {@code role}) on every request (see {@code SecurityConfig}); it is no longer stored in a
 * session, so it never carries a password hash and can change freely. Kept as a {@code UserDetails} with the
 * same constructor as before, so the controllers and their tests did not have to change.
 */
public final class CurrentUser implements UserDetails, CredentialsContainer {

    @Serial
    private static final long serialVersionUID = 1L;

    private final long id;
    private final String email;
    private final Role role;
    private final boolean enabled;
    private String passwordHash;

    public CurrentUser(long id, String email, Role role, String passwordHash, boolean enabled) {
        this.id = id;
        this.email = email;
        this.role = role;
        this.passwordHash = passwordHash;
        this.enabled = enabled;
    }

    public long getId() {
        return id;
    }

    public Role getRole() {
        return role;
    }

    @Override
    public String getUsername() {
        return email;
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority(role.authority()));
    }

    /** False for suspended accounts, so Spring Security refuses their login (FR-F19.12). */
    @Override
    public boolean isEnabled() {
        return enabled;
    }

    /** Called by Spring Security after login, so the password hash is not kept in the session. */
    @Override
    public void eraseCredentials() {
        passwordHash = null;
    }
}