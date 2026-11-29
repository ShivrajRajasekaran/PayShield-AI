package com.payshield.common.audit;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Append-only audit trail (DB trigger enforces). Joins the caller's transaction. */
@Component
public class AuditLog {
    public record Event(long id, String entityType, UUID entityId, String actor, String action, Instant occurredAt, String detailsJson) {}

    /** Mirrors ck_audit_correlation; anything else is dropped rather than failing the business transaction. */
    private static final Pattern CORRELATION_ID = Pattern.compile("^[A-Za-z0-9-]{8,64}$");

    private final JdbcClient jdbc; private final JsonMapper json; private final Clock clock;
    public AuditLog(JdbcClient jdbc, JsonMapper json, Clock clock) { this.jdbc = jdbc; this.json = json; this.clock = clock; }

    /**
     * Appends one event. {@code details} must hold ids, amounts (paise) and machine codes ONLY — never emails, names,
     * VPAs, phone numbers, tokens or request bodies; the audit trail is append-only, so PII written here cannot be erased.
     *
     * @param details serialised as a JSON object; {@code null} means {@code {}}
     * @throws IllegalArgumentException if {@code entityType}/{@code action} break the schema's length limits, or
     *         {@code details} does not serialise to a JSON object — checked before any SQL runs
     */
    public void record(String entityType, UUID entityId, Actor actor, String action, Map<String, ?> details) {
        requireLength(entityType, 32, "entityType");
        requireLength(action, 48, "action");
        var tree = json.valueToTree(details == null ? Map.of() : details);
        if (!tree.isObject()) throw new IllegalArgumentException("audit details must serialise to a JSON object");
        String cid = MDC.get("correlationId");
        jdbc.sql("""
            insert into audit_events(entity_type, entity_id, actor, action, occurred_at, correlation_id, details_json)
            values (:type, :id, :actor, :action, :at, :cid, cast(:details as jsonb))""")
            .param("type", entityType).param("id", entityId).param("actor", actor.id()).param("action", action)
            .param("at", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
            .param("cid", cid != null && CORRELATION_ID.matcher(cid).matches() ? cid : null)
            .param("details", json.writeValueAsString(tree))
            .update();
    }

    private static void requireLength(String value, int max, String name) {
        if (value == null || value.isEmpty() || value.length() > max) throw new IllegalArgumentException(name + " must be 1.." + max + " chars");
    }

    public List<Event> timeline(String entityType, UUID entityId) {
        return jdbc.sql("select id, entity_type, entity_id, actor, action, occurred_at, details_json::text from audit_events where entity_type = ? and entity_id = ? order by id")
            .params(entityType, entityId)
            .query((rs, n) -> new Event(rs.getLong(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5),
                                        rs.getObject(6, OffsetDateTime.class).toInstant(), rs.getString(7)))
            .list();
    }
}
