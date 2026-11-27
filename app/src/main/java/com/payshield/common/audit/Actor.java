package com.payshield.common.audit;

import java.util.UUID;
import java.util.regex.Pattern;

/** Audit actor ids. Never contains an email or other PII; the format mirrors ck_audit_actor. */
public record Actor(String id) {
    private static final Pattern ID = Pattern.compile("^(system|(customer|admin|provider):[A-Za-z0-9-]{1,40})$");
    public static final Actor SYSTEM = new Actor("system");

    public Actor {
        if (id == null || !ID.matcher(id).matches()) throw new IllegalArgumentException("invalid audit actor id");
    }
    public static Actor customer(UUID id) { return new Actor("customer:" + id); }
    public static Actor admin(UUID id) { return new Actor("admin:" + id); }
    public static Actor provider(String name) { return new Actor("provider:" + name); }
}
