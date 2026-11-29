package com.payshield.reconciliation;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * {@code payshield.reconciliation.cases{status=OPEN|ESCALATED}}: the unresolved backlog, the signal to alert on (an
 * ESCALATED count above zero needs a person). Counted from the database (index ix_recon_cases_due), cached for 10 s so a
 * scrape storm cannot turn into a query storm.
 */
@Component
class ReconciliationMetrics {
    private static final Duration TTL = Duration.ofSeconds(10);
    private final JdbcClient jdbc; private final Clock clock;
    private volatile Map<String, Long> counts = Map.of(); private volatile Instant fetchedAt = Instant.EPOCH;

    ReconciliationMetrics(JdbcClient jdbc, Clock clock, MeterRegistry meters) {
        this.jdbc = jdbc; this.clock = clock;
        for (String status : new String[] {"OPEN", "ESCALATED"})
            Gauge.builder("payshield.reconciliation.cases", this, m -> m.count(status)).tag("status", status)
                .description("Unresolved reconciliation cases").register(meters);
    }

    private long count(String status) {
        if (Duration.between(fetchedAt, clock.instant()).abs().compareTo(TTL) > 0) {
            var fresh = new ConcurrentHashMap<String, Long>();
            jdbc.sql("select status, count(*) from reconciliation_cases where status <> 'RESOLVED' group by status")
                .query((rs, i) -> fresh.put(rs.getString(1), rs.getLong(2))).list();
            counts = fresh; fetchedAt = clock.instant();
        }
        return counts.getOrDefault(status, 0L);
    }
}
