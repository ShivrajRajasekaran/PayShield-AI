package com.payshield.common.audit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** Fail fast before any SQL: a CHECK violation would abort the business transaction the audit row joins. */
class AuditLogTest {
    final JdbcClient jdbc = mock(JdbcClient.class);
    final AuditLog audit = new AuditLog(jdbc, JsonMapper.builder().build(), Clock.systemUTC());

    @ParameterizedTest(name = "type={0} action={1}")
    @CsvSource(nullValues = "NULL", value = {
        "NULL, X", "'', X", "a23456789012345678901234567890123, X",                         // entity_type 1..32
        "payment_attempt, NULL", "payment_attempt, ''", "payment_attempt, a234567890123456789012345678901234567890123456789"}) // action 1..48
    void rejectsLengthsTheSchemaWouldRefuse(String entityType, String action) {
        assertThatThrownBy(() -> audit.record(entityType, UUID.randomUUID(), Actor.SYSTEM, action, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(jdbc);
    }
}
