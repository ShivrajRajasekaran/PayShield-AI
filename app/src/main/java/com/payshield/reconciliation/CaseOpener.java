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
 * Opens at most one case per due, unresolved attempt (uq_recon_cases_one_open_per_attempt + ON CONFLICT: concurrent
 * openers converge). An attempt with contradicted evidence (ESCALATED) opens straight into ESCALATED for a person.
 * The case keeps the attempt's due time, so the oldest problem is claimed first. One transaction: rows + their audit.
 */
@Component
class CaseOpener {
    private final JdbcClient jdbc; private final TransactionTemplate tx; private final AuditLog audit;
    CaseOpener(JdbcClient jdbc, TransactionTemplate tx, AuditLog audit) { this.jdbc = jdbc; this.tx = tx; this.audit = audit; }

    int openDue(Instant now) {
        return tx.execute(s -> {
            var opened = jdbc.sql("""
                insert into reconciliation_cases(id, attempt_id, reason, status, next_check_at, created_at, updated_at)
                select gen_random_uuid(), a.id,
                       case when a.recovery_status = 'ESCALATED' then 'PROVIDER_DATA_CONFLICT'
                            when a.recovery_status = 'REFUND_PENDING' then 'REFUND_PENDING'
                            when a.provider_status = 'SUCCEEDED' then 'CREDIT_PENDING'
                            when a.provider_status in ('UNKNOWN', 'NOT_STARTED') then 'INITIATION_UNKNOWN'
                            else 'CONFIRMATION_OVERDUE' end,
                       case when a.recovery_status = 'ESCALATED' then 'ESCALATED' else 'OPEN' end,
                       a.next_check_at, :now, :now
                  from payment_attempts a
                 where a.next_check_at <= :now
                   and (a.provider_status in ('NOT_STARTED', 'INITIATED', 'PENDING', 'UNKNOWN')
                        or (a.provider_status = 'SUCCEEDED' and a.wallet_status in ('NOT_CREDITED', 'CREDIT_EXCEPTION')
                            and a.recovery_status not in ('REFUNDED', 'REVERSED', 'REFUND_PENDING'))
                        or a.recovery_status in ('ESCALATED', 'REFUND_PENDING'))
                   and not exists (select 1 from reconciliation_cases c where c.attempt_id = a.id and c.status <> 'RESOLVED')
                on conflict do nothing
                returning id, attempt_id, reason""")
                .param("now", Timestamp.from(now))
                .query((rs, i) -> new Object[] {rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)}).list();
            for (var row : opened)
                audit.record("reconciliation_case", (UUID) row[0], Actor.SYSTEM, "CASE_OPENED",
                             Map.of("attemptId", row[1].toString(), "reason", row[2]));
            return opened.size();
        });
    }
}
