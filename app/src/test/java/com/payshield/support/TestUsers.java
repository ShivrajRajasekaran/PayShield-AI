package com.payshield.support;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.identity.Role;
import java.util.UUID;

public final class TestUsers {
    private TestUsers() {}
    public static CustomerPrincipal customer() { return customer(UUID.randomUUID()); }
    public static CustomerPrincipal customer(UUID id) { return new CustomerPrincipal(id, "{noop}x", Role.CUSTOMER); }
    public static CustomerPrincipal admin() { return new CustomerPrincipal(UUID.randomUUID(), "{noop}x", Role.ADMIN); }
}
