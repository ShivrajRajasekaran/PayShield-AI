package com.payshield.risk.telemetry;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.OptionalDouble;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Provider features from PRIOR attempts only, with the same causal windows as the training generator: a timeout is known
 * 3 s after initiation (read timeout), a delay label once the confirmation deadline has passed. Fewer than
 * {@value #MIN_OBSERVATIONS} attempts → empty ("unknown"), never "0 %".
 */
@Component
public class ProviderOutcomeStats {
    static final int MIN_OBSERVATIONS = 5;
    private final JdbcClient jdbc;
    ProviderOutcomeStats(JdbcClient jdbc) { this.jdbc = jdbc; }

    public OptionalDouble timeoutRate5m(Instant now) {
        return rate(jdbc.sql("""
            select count(*) as n, count(*) filter (where initiation_outcome = 'INDETERMINATE') as k
            from payment_attempts where initiated_at >= :from and initiated_at <= :to""")
            .param("from", Timestamp.from(now.minus(Duration.ofMinutes(5)))).param("to", Timestamp.from(now.minusSeconds(3))));
    }

    public OptionalDouble confirmationDelayRate15m(Instant now, Duration deadline) {
        Instant to = now.minus(deadline);
        return rate(jdbc.sql("""
            select count(*) as n,
                   count(*) filter (where provider_verified_at is null
                                       or provider_verified_at > initiated_at + :deadlineSeconds * interval '1 second') as k
            from payment_attempts where initiated_at >= :from and initiated_at <= :to""")
            .param("from", Timestamp.from(to.minus(Duration.ofMinutes(15)))).param("to", Timestamp.from(to)).param("deadlineSeconds", deadline.toSeconds()));
    }

    private static OptionalDouble rate(JdbcClient.StatementSpec spec) {
        return spec.query((rs, i) -> rs.getLong("n") < MIN_OBSERVATIONS ? OptionalDouble.empty() : OptionalDouble.of(rs.getLong("k") / (double) rs.getLong("n")))
            .single();
    }
}
