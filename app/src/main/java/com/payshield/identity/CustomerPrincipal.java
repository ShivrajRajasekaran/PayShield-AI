package com.payshield.identity;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/** The authenticated principal. Carries the id only (no email) so ownership checks never touch PII. */
public record CustomerPrincipal(UUID id, String passwordHash, Role role) implements UserDetails {
    @Override public Collection<? extends GrantedAuthority> getAuthorities() { return List.of(new SimpleGrantedAuthority("ROLE_" + role)); }
    @Override public String getPassword() { return passwordHash; }
    @Override public String getUsername() { return id.toString(); }
    public String roleLabel() { return role == Role.ADMIN ? "Admin" : "Customer"; }
    /** Security debug logging prints the principal; never include the hash. */
    @Override public String toString() { return "CustomerPrincipal[id=" + id + ", role=" + role + "]"; }
}
