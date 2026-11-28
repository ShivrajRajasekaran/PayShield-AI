package com.payshield.risk;

import com.payshield.riskmodel.ReasonCode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** One persisted pre-payment assessment. {@code riskIndex} is null for UNKNOWN and for a hard outage. */
public record RiskAssessment(UUID id, UUID intentId, Integer riskIndex, RiskLevel level, boolean hardOutage, List<ReasonCode> reasons,
                             String modelVersion, boolean telemetryComplete, Instant createdAt, Instant expiresAt, Instant acknowledgedAt) {
    public Gate gate() { return Gate.of(level, hardOutage); }
    public boolean expiredAt(Instant now) { return !now.isBefore(expiresAt); }
}
