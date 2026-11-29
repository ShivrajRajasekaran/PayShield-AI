package com.payshield.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.annotation.JsonValue;
import com.payshield.support.IntegrationTestBase;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class AuditLogIT extends IntegrationTestBase {
    @Autowired AuditLog audit; @Autowired JdbcClient jdbc;

    record Row(String actor, String action, String jsonType, String amountPaise, String raw, String correlationId) {}

    Row row(UUID entityId) {
        return jdbc.sql("""
            select actor, action, jsonb_typeof(details_json) as type, details_json->>'amountPaise' as details,
                   details_json::text as raw, correlation_id from audit_events where entity_id = ?""")
            .param(entityId)
            .query((rs, n) -> new Row(rs.getString("actor"), rs.getString("action"), rs.getString("type"),
                                      rs.getString("details"), rs.getString("raw"), rs.getString("correlation_id")))
            .single();
    }

    @Test void recordsActorActionAndJsonObjectWithoutCorrelationOutsideARequest() {
        MDC.remove("correlationId");
        var customer = UUID.randomUUID(); var entity = UUID.randomUUID();
        audit.record("topup_intent", entity, Actor.customer(customer), "TOPUP_REQUESTED", Map.of("amountPaise", 50_000, "code", "OK"));

        var r = row(entity);
        assertThat(r.actor()).isEqualTo("customer:" + customer);
        assertThat(r.action()).isEqualTo("TOPUP_REQUESTED");
        assertThat(r.jsonType()).isEqualTo("object");
        assertThat(r.amountPaise()).isEqualTo("50000");
        assertThat(r.correlationId()).isNull();
        assertThat(audit.timeline("topup_intent", entity)).singleElement()
                .satisfies(e -> assertThat(e.detailsJson()).contains("\"code\": \"OK\""));
    }

    @Test void nullDetailsAreStoredAsEmptyObject() {
        var entity = UUID.randomUUID();
        audit.record("payment_attempt", entity, Actor.SYSTEM, "NOTHING", null);
        assertThat(row(entity).raw()).isEqualTo("{}");
    }

    @Test void storesCorrelationIdFromMdc() {
        var entity = UUID.randomUUID();
        try (var ignored = MDC.putCloseable("correlationId", "test-cid-12345678")) {
            audit.record("payment_attempt", entity, Actor.provider("simupi"), "WEBHOOK_RECEIVED", Map.of());
        }
        assertThat(row(entity).correlationId()).isEqualTo("test-cid-12345678");
    }

    /** A malformed correlation id must never abort the business transaction the audit row joins. */
    @Test void dropsMalformedCorrelationId() {
        var entity = UUID.randomUUID();
        try (var ignored = MDC.putCloseable("correlationId", "bad id; drop table")) {
            audit.record("payment_attempt", entity, Actor.SYSTEM, "X", Map.of());
        }
        assertThat(row(entity).correlationId()).isNull();
    }

    static final class ScalarMap extends HashMap<String, Object> {
        @JsonValue String scalar() { return "not-an-object"; }
    }

    @Test void rejectsDetailsThatDoNotSerializeToAnObject() {
        var entity = UUID.randomUUID();
        assertThatThrownBy(() -> audit.record("payment_attempt", entity, Actor.SYSTEM, "X", new ScalarMap()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.sql("select count(*) from audit_events where entity_id = ?").param(entity).query(Integer.class).single()).isZero();
    }
}
