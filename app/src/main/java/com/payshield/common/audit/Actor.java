package com.payshield.common.audit;

import java.util.UUID;

/** Audit actor ids. Never contains an email or other PII. */
public record Actor(String id) {
    public static final Actor SYSTEM = new Actor("system");
    public static Actor customer(UUID id) { return new Actor("customer:" + id); }
    public static Actor admin(UUID id) { return new Actor("admin:" + id); }
    public static Actor provider(String name) { return new Actor("provider:" + name); }
}
