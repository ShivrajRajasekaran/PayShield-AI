package com.payshield.risk;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.ReasonCode;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * @param features      empty when telemetry is missing or stale: the policy then answers UNKNOWN without scoring
 * @param issues        why features are empty (TELEMETRY_MISSING / TELEMETRY_STALE)
 * @param raw           what was observed, persisted with the assessment for audit (no PII)
 */
public record CollectedFeatures(Optional<PaymentFeatures> features, List<ReasonCode> issues, boolean hardOutage,
                                List<ReasonCode> outageReasons, Map<String, Object> raw) {}
