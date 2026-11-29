package com.payshield;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payshield.support.Fixtures;
import com.payshield.support.IntegrationTestBase;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Financial invariants enforced by the database itself (CLAUDE.md invariant 2). */
class SchemaConstraintsIT extends IntegrationTestBase {
    @Autowired JdbcClient jdbc;
    Fixtures fx;

    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    private void insertEntry(Fixtures.Graph g, String type) {
        jdbc.sql("insert into wallet_entries(id,wallet_id,attempt_id,entry_type,amount_paise,balance_after_paise) values (?,?,?,?,?,?)")
            .params(UUID.randomUUID(), g.walletId(), g.attemptId(), type, 50_000, 50_000).update();
    }

    @Test void walletEntryIsUniquePerAttemptAndType() {
        var g = fx.succeededUncredited(50_000);
        insertEntry(g, "CREDIT");
        assertThatThrownBy(() -> insertEntry(g, "CREDIT")).isInstanceOf(DuplicateKeyException.class);
        assertThatCode(() -> insertEntry(g, "REVERSAL")).doesNotThrowAnyException();   // one compensating entry allowed
    }

    @Test void providerEventIsUniquePerProviderAndEventId() {
        String sql = "insert into provider_events(id,provider,event_id,event_type,payload_hash,processing_status) "
                   + "values (?,?,'evt_dup','payment.succeeded',?,'RECEIVED')";
        jdbc.sql(sql).params(UUID.randomUUID(), "simupi", "a".repeat(64)).update();
        assertThatThrownBy(() -> jdbc.sql(sql).params(UUID.randomUUID(), "simupi", "a".repeat(64)).update())
            .isInstanceOf(DuplicateKeyException.class);
        assertThatCode(() -> jdbc.sql(sql).params(UUID.randomUUID(), "otherpsp", "a".repeat(64)).update())
            .doesNotThrowAnyException();                                                // scoped per provider
    }

    @Test void onlyOneNonFailedAttemptPerIntent() {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        fx.attempt(i, w, 50_000, "FAILED", "NOT_CREDITED");
        fx.attempt(i, w, 50_000, "PENDING", "NOT_CREDITED");                            // a FAILED sibling is allowed
        assertThatThrownBy(() -> fx.attempt(i, w, 50_000, "UNKNOWN", "NOT_CREDITED")).isInstanceOf(DuplicateKeyException.class);
    }

    @Test void noSecondAttemptAfterSuccess() {
        var g = fx.succeededUncredited(50_000);
        var intent = g.intentId();
        assertThatThrownBy(() -> fx.attempt(intent, g.walletId(), 50_000, "NOT_STARTED", "NOT_CREDITED"))
            .isInstanceOf(DuplicateKeyException.class);
    }

    @Test void walletCannotBeCreditedUnlessProviderSucceeded() {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        assertThatThrownBy(() -> fx.attempt(i, w, 50_000, "PENDING", "CREDITED")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void walletBalanceCannotGoNegative() {
        var w = fx.wallet(fx.customer("CUSTOMER"), 0);
        assertThatThrownBy(() -> jdbc.sql("update wallets set balance_paise = -1 where id = ?").param(w).update())
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void amountsMustBePositiveAndCurrencyInr() {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0);
        assertThatThrownBy(() -> fx.intent(c, w, 0, "OPEN")).isInstanceOf(DataIntegrityViolationException.class);
        var valid = fx.intent(c, w, 50_000, "OPEN");
        assertThatThrownBy(() -> jdbc.sql("update topup_intents set currency = 'USD' where id = ?").param(valid).update())
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void idempotencyKeyIsUniquePerCustomer() {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0);
        String sql = """
            insert into topup_intents(id,customer_id,wallet_id,amount_paise,currency,idempotency_key,request_hash,status,expires_at)
            values (?,?,?,50000,'INR','same-key-0001',?,'OPEN',now() + interval '15 minutes')""";
        jdbc.sql(sql).params(UUID.randomUUID(), c, w, "0".repeat(64)).update();
        assertThatThrownBy(() -> jdbc.sql(sql).params(UUID.randomUUID(), c, w, "0".repeat(64)).update())
            .isInstanceOf(DuplicateKeyException.class);
    }

    @Test void auditEventsAndWalletEntriesAreAppendOnly() {
        var g = fx.succeededUncredited(50_000);
        insertEntry(g, "CREDIT");
        assertThatThrownBy(() -> jdbc.sql("update wallet_entries set amount_paise = 1 where attempt_id = ?").param(g.attemptId()).update())
            .isInstanceOf(DataAccessException.class).hasMessageContaining("append-only");
        jdbc.sql("insert into audit_events(entity_type,entity_id,actor,action) values ('test',?,'system','X')").param(g.attemptId()).update();
        assertThatThrownBy(() -> jdbc.sql("delete from audit_events where entity_id = ?").param(g.attemptId()).update())
            .isInstanceOf(DataAccessException.class).hasMessageContaining("append-only");
    }

    @Test void oneOpenReconciliationCasePerAttempt() {
        var g = fx.succeededUncredited(50_000);
        String sql = "insert into reconciliation_cases(id,attempt_id,reason,status,next_check_at) values (?,?,'CREDIT_PENDING',?,now())";
        jdbc.sql(sql).params(UUID.randomUUID(), g.attemptId(), "OPEN").update();
        assertThatThrownBy(() -> jdbc.sql(sql).params(UUID.randomUUID(), g.attemptId(), "ESCALATED").update())
            .isInstanceOf(DuplicateKeyException.class);
    }

    @Test void customerEmailIsUniqueCaseInsensitively() {
        String sql = "insert into customers(id,email,password_hash,role) values (?,?,'{noop}unused','CUSTOMER')";
        jdbc.sql(sql).params(UUID.randomUUID(), "Case.Test@payshield.test").update();
        assertThatThrownBy(() -> jdbc.sql(sql).params(UUID.randomUUID(), "case.test@PAYSHIELD.test").update())
            .isInstanceOf(DuplicateKeyException.class);
    }

    @Test void flywayAppliedV1() {
        assertThat(jdbc.sql("select count(*) from flyway_schema_history where version = '1' and success").query(Integer.class).single())
            .isEqualTo(1);
    }
}
