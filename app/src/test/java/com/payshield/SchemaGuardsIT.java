package com.payshield;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.support.IntegrationTestBase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Schema conventions (CLAUDE.md invariant 1, postgresql skill) and index usability for the due-job queries. */
class SchemaGuardsIT extends IntegrationTestBase {
    static final List<String> TABLES = List.of("customers", "wallets", "topup_intents", "risk_assessments", "payment_attempts",
        "provider_events", "webhook_rejections", "wallet_entries", "reconciliation_cases", "audit_events",
        "payment_requests");                                                    // V3: idempotent pay

    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    @Test void allTablesExist() {
        var actual = jdbc.sql("select table_name from information_schema.tables where table_schema = 'public' and table_name <> 'flyway_schema_history'")
            .query(String.class).list();
        assertThat(actual).containsExactlyInAnyOrderElementsOf(TABLES);
    }

    @Test void timestampsAreTimestamptz() {
        assertThat(columnsOfType("timestamp without time zone")).isEmpty();
    }

    @Test void noVarcharOrCharColumns() {
        assertThat(columnsOfType("character varying")).isEmpty();
        assertThat(columnsOfType("character")).isEmpty();
    }

    @Test void moneyColumnsAreBigint() {
        var money = jdbc.sql("""
            select table_name || '.' || column_name || ':' || data_type from information_schema.columns
            where table_schema = 'public' and column_name like '%paise'""").query(String.class).list();
        assertThat(money).isNotEmpty().allSatisfy(c -> assertThat(c).endsWith(":bigint"));
    }

    @Test void everyForeignKeyIsIndexed() {
        // FK columns that are not the leading column of any index (PostgreSQL does not index FKs automatically).
        var unindexed = jdbc.sql("""
            select c.conrelid::regclass || '.' || a.attname
            from pg_constraint c
            join pg_attribute a on a.attrelid = c.conrelid and a.attnum = c.conkey[1]
            where c.contype = 'f' and c.connamespace = 'public'::regnamespace
              and not exists (select 1 from pg_index i where i.indrelid = c.conrelid and i.indkey[0] = c.conkey[1])""")
            .query(String.class).list();
        assertThat(unindexed).isEmpty();
    }

    @Test void reconciliationClaimUsesDuePartialIndex() {
        assertThat(plan("""
            select id from reconciliation_cases
            where status <> 'RESOLVED' and next_check_at <= now() and (lease_until is null or lease_until < now())
            order by next_check_at limit 20 for update skip locked""")).contains("ix_recon_cases_due");
    }

    @Test void dueAttemptSweepUsesPartialIndex() {
        assertThat(plan("select id from payment_attempts where next_check_at <= now()")).contains("ix_payment_attempts_due");
    }

    @Test void intentExpirySweepUsesPartialIndex() {
        assertThat(plan("select id from topup_intents where status = 'OPEN' and expires_at <= now()")).contains("ix_topup_intents_open_expiry");
    }

    private List<String> columnsOfType(String type) {
        return jdbc.sql("select table_name || '.' || column_name from information_schema.columns where table_schema = 'public' "
                      + "and table_name <> 'flyway_schema_history' and data_type = ?").param(type).query(String.class).list();
    }

    /** EXPLAIN with seq scans disabled: proves the partial-index predicate matches the query shape (tables are near-empty). */
    private String plan(String sql) {
        return tx.execute(s -> {
            jdbc.sql("set local enable_seqscan = off").update();
            return String.join("\n", jdbc.sql("explain " + sql).query(String.class).list());
        });
    }
}
