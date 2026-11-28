package com.payshield.risk;

import com.payshield.riskmodel.ReasonCode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** JdbcClient because of the JSONB column (plan §0.1). */
@Repository
public class RiskAssessmentRepository {
    private final JdbcClient jdbc;
    RiskAssessmentRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public void insert(RiskAssessment a, String featuresJson) {
        jdbc.sql("""
            insert into risk_assessments(id,intent_id,features_json,score,level,hard_outage,reason_codes,model_version,telemetry_complete,created_at,expires_at)
            values (:id,:intent,cast(:features as jsonb),:score,:level,:outage,:reasons,:model,:complete,:created,:expires)""")
            .param("id", a.id()).param("intent", a.intentId()).param("features", featuresJson).param("score", a.riskIndex())
            .param("level", a.level().name()).param("outage", a.hardOutage())
            .param("reasons", a.reasons().stream().map(Enum::name).collect(Collectors.joining(",")))
            .param("model", a.modelVersion()).param("complete", a.telemetryComplete())
            .param("created", Timestamp.from(a.createdAt())).param("expires", Timestamp.from(a.expiresAt())).update();
    }

    public Optional<RiskAssessment> latest(UUID intentId) {
        return jdbc.sql("select * from risk_assessments where intent_id = ? order by created_at desc, id limit 1").param(intentId)
            .query((rs, i) -> map(rs)).optional();
    }

    /** First acknowledgement wins; returns whether this call recorded it. */
    public boolean acknowledge(UUID id, Instant at) {
        return jdbc.sql("update risk_assessments set acknowledged_at = ? where id = ? and acknowledged_at is null").params(Timestamp.from(at), id).update() == 1;
    }

    private static RiskAssessment map(ResultSet rs) throws SQLException {
        String codes = rs.getString("reason_codes");
        var reasons = codes.isBlank() ? List.<ReasonCode>of() : Arrays.stream(codes.split(",")).map(ReasonCode::valueOf).toList();
        Timestamp ack = rs.getTimestamp("acknowledged_at");
        return new RiskAssessment(rs.getObject("id", UUID.class), rs.getObject("intent_id", UUID.class), (Integer) rs.getObject("score"),
            RiskLevel.valueOf(rs.getString("level")), rs.getBoolean("hard_outage"), reasons, rs.getString("model_version"),
            rs.getBoolean("telemetry_complete"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("expires_at").toInstant(),
            ack == null ? null : ack.toInstant());
    }
}
