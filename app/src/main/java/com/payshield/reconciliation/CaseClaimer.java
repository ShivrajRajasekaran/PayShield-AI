package com.payshield.reconciliation;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One short transaction: lease due cases with FOR UPDATE SKIP LOCKED (concurrent workers take disjoint rows and never
 * wait on each other). The row locks end at commit, BEFORE any provider call; the lease (lease_until) is what survives.
 */
@Component
class CaseClaimer {
    record Claim(UUID caseId, UUID attemptId, boolean recheckRequested) {}
    private final JdbcClient jdbc; private final TransactionTemplate tx; private final ReconciliationProperties props;
    CaseClaimer(JdbcClient jdbc, TransactionTemplate tx, ReconciliationProperties props) { this.jdbc = jdbc; this.tx = tx; this.props = props; }

    List<Claim> claim(String owner, Instant now, int batch) {
        return tx.execute(s -> jdbc.sql("""
            update reconciliation_cases set lease_owner = :owner, lease_until = :until, updated_at = :now
             where id in (select id from reconciliation_cases
                           where status <> 'RESOLVED' and next_check_at <= :now and (lease_until is null or lease_until <= :now)
                           order by next_check_at
                           limit :batch
                           for update skip locked)
            returning id, attempt_id, recheck_requested_by is not null""")
            .param("owner", owner).param("until", Timestamp.from(now.plus(props.lease()))).param("now", Timestamp.from(now))
            .param("batch", batch)
            .query((rs, i) -> new Claim(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getBoolean(3))).list());
    }
}
