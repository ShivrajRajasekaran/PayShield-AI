package com.payshield.identity;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.security.core.CredentialsContainer;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/**
 * The authenticated principal. Carries the id only (no email) so ownership checks never touch PII.
 * Not a record: {@link CredentialsContainer} lets Spring Security drop the hash after login, so it never
 * sits in the HTTP session or reaches a view as {@code currentUser}.
 */
public final class CustomerPrincipal implements UserDetails, CredentialsContainer {
    private final UUID id;
    private final Role role;
    private String passwordHash;

    public CustomerPrincipal(UUID id, String passwordHash, Role role) {
        this.id = Objects.requireNonNull(id); this.passwordHash = passwordHash; this.role = Objects.requireNonNull(role);
    }

    public UUID id() { return id; }
    public Role role() { return role; }
    public String roleLabel() { return role == Role.ADMIN ? "Admin" : "Customer"; }

    @Override public Collection<? extends GrantedAuthority> getAuthorities() { return List.of(new SimpleGrantedAuthority("ROLE_" + role)); }
    @Override public String getPassword() { return passwordHash; }
    @Override public String getUsername() { return id.toString(); }
    @Override public void eraseCredentials() { passwordHash = null; }

    @Override public boolean equals(Object o) { return o instanceof CustomerPrincipal p && id.equals(p.id) && role == p.role; }
    @Override public int hashCode() { return Objects.hash(id, role); }
    /** Security debug logging prints the principal; never include the hash. */
    @Override public String toString() { return "CustomerPrincipal[id=" + id + ", role=" + role + "]"; }
}
