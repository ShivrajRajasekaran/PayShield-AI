package com.payshield.support;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Inserts rows directly so constraint/locking tests do not depend on services under test. */
public final class Fixtures {
    public record Graph(UUID customerId, UUID walletId, UUID intentId, UUID attemptId) {}

    private final JdbcClient jdbc;

    public Fixtures(JdbcClient jdbc) { this.jdbc = jdbc; }

    public UUID customer(String role) {
        var id = UUID.randomUUID();
        jdbc.sql("insert into customers(id,email,password_hash,role) values (?,?,?,?)")
            .params(id, id + "@payshield.test", "{noop}unused", role).update();
        return id;
    }

    public UUID wallet(UUID customerId, long balancePaise) {
        var id = UUID.randomUUID();
        jdbc.sql("insert into wallets(id,customer_id,balance_paise) values (?,?,?)").params(id, customerId, balancePaise).update();
        return id;
    }

    public UUID intent(UUID customerId, UUID walletId, long amountPaise, String status) {
        return intent(customerId, walletId, amountPaise, status, null, "0".repeat(64));
    }

    /** @param idempotencyKey {@code null} uses the intent id */
    public UUID intent(UUID customerId, UUID walletId, long amountPaise, String status, String idempotencyKey, String requestHash) {
        var id = UUID.randomUUID();
        jdbc.sql("""
            insert into topup_intents(id,customer_id,wallet_id,amount_paise,currency,idempotency_key,request_hash,status,expires_at)
            values (?,?,?,?,'INR',?,?,?,?)""")
            .params(id, customerId, walletId, amountPaise, idempotencyKey == null ? id.toString() : idempotencyKey, requestHash, status,
                    Timestamp.from(Instant.now().plus(15, ChronoUnit.MINUTES))).update();
        return id;
    }

    public UUID attempt(UUID intentId, UUID walletId, long amountPaise, String providerStatus, String walletStatus) {
        var id = UUID.randomUUID();
        jdbc.sql("""
            insert into payment_attempts(id,intent_id,wallet_id,amount_paise,currency,provider,provider_reference,idempotency_key,
                                         provider_status,wallet_status,recovery_status)
            values (?,?,?,?,'INR','simupi',?,?,?,?,'NONE')""")
            .params(id, intentId, walletId, amountPaise, "SIM-" + id.toString().substring(0, 8), "ps-" + id, providerStatus, walletStatus)
            .update();
        return id;
    }

    /** An attempt as left by a crash right after the pay transaction: NOT_STARTED, never sent, no provider reference. */
    public UUID notStartedAttempt(UUID intentId, UUID walletId, long amountPaise, Instant createdAt) {
        var id = UUID.randomUUID();
        jdbc.sql("""
            insert into payment_attempts(id,intent_id,wallet_id,amount_paise,currency,provider,idempotency_key,
                                         provider_status,wallet_status,recovery_status,created_at,updated_at)
            values (?,?,?,?,'INR','simupi',?,'NOT_STARTED','NOT_CREDITED','NONE',?,?)""")
            .params(id, intentId, walletId, amountPaise, "ps-" + id, Timestamp.from(createdAt), Timestamp.from(createdAt)).update();
        return id;
    }

    public Graph succeededUncredited(long amountPaise) {
        var c = customer("CUSTOMER");
        return succeededUncredited(c, wallet(c, 0), amountPaise);
    }

    /** Another verified-but-uncredited top-up on an existing wallet. */
    public Graph succeededUncredited(UUID customerId, UUID walletId, long amountPaise) {
        var i = intent(customerId, walletId, amountPaise, "PAYING");
        return new Graph(customerId, walletId, i, attempt(i, walletId, amountPaise, "SUCCEEDED", "NOT_CREDITED"));
    }

    /** A risk assessment valid for 30 s from {@code createdAt}; UNKNOWN and hard-outage rows carry no score (schema rule). */
    public UUID assessment(UUID intentId, String level, boolean hardOutage, Instant createdAt) {
        var id = UUID.randomUUID();
        jdbc.sql("""
            insert into risk_assessments(id,intent_id,features_json,score,level,hard_outage,reason_codes,model_version,telemetry_complete,created_at,expires_at)
            values (?,?,'{}'::jsonb,?,?,?,'','test',true,?,?)""")
            .params(id, intentId, "UNKNOWN".equals(level) || hardOutage ? null : 50, level, hardOutage,
                    java.sql.Timestamp.from(createdAt), java.sql.Timestamp.from(createdAt.plusSeconds(30))).update();
        return id;
    }

    public long balance(UUID walletId) {
        return jdbc.sql("select balance_paise from wallets where id = ?").param(walletId).query(Long.class).single();
    }

    public int entries(UUID attemptId, String type) {
        return jdbc.sql("select count(*) from wallet_entries where attempt_id = ? and entry_type = ?")
            .params(attemptId, type).query(Integer.class).single();
    }
}
