package com.payshield.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ActorTest {
    @Test void factoriesProduceSchemaValidIds() {
        var id = UUID.randomUUID();
        assertThat(Actor.SYSTEM.id()).isEqualTo("system");
        assertThat(Actor.customer(id).id()).isEqualTo("customer:" + id);
        assertThat(Actor.admin(id).id()).isEqualTo("admin:" + id);
        assertThat(Actor.provider("simupi").id()).isEqualTo("provider:simupi");
    }

    /** Mirrors ck_audit_actor; an email (PII) can never become an actor id. */
    @ParameterizedTest @NullAndEmptySource
    @ValueSource(strings = {"customer:a@b.com", "customer:", "root", "customer:" + "x" + "0123456789012345678901234567890123456789",
                            "provider:sim upi", "System", "customer:abc;drop"})
    void rejectsIdsTheSchemaWouldRefuse(String id) {
        assertThatThrownBy(() -> new Actor(id)).isInstanceOf(IllegalArgumentException.class);
    }
}
