package com.payshield.reconciliation;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * OPEN intents past their TTL with no live attempt become EXPIRED. A concurrent pay holds the intent row lock and marks it
 * PAYING; this UPDATE waits for it and then re-checks status = 'OPEN' on the new row version, so it never expires a paid one.
 */
@Component
class IntentExpiryJob {
    private final JdbcClient jdbc; private final TransactionTemplate tx; private final AuditLog audit;
    IntentExpiryJob(JdbcClient jdbc, TransactionTemplate tx, AuditLog audit) { this.jdbc = jdbc; this.tx = tx; this.audit = audit; }

    int expire(Instant now) {
        return tx.execute(s -> {
            var ids = jdbc.sql("""
                update topup_intents i set status = 'EXPIRED', updated_at = :now, version = version + 1
                 where i.status = 'OPEN' and i.expires_at <= :now
                   and not exists (select 1 from payment_attempts a where a.intent_id = i.id and a.provider_status <> 'FAILED')
                returning id""")
                .param("now", Timestamp.from(now)).query(UUID.class).list();
            ids.forEach(id -> audit.record("topup_intent", id, Actor.SYSTEM, "INTENT_EXPIRED", Map.of()));
            return ids.size();
        });
    }
}
