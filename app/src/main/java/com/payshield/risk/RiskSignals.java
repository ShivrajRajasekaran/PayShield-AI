package com.payshield.risk;

import static com.payshield.riskmodel.RuleBasedRiskPredictor.*;

import com.payshield.riskmodel.ReasonCode;
import java.util.List;

/**
 * Plain-language signal rows for Screen 2, using the SAME thresholds as the rule baseline so a signal and a reason never
 * disagree. Tone: success / warning / danger / unknown — "unknown" is never styled as healthy.
 */
public final class RiskSignals {
    public record Signal(String name, String value, String tone) {}
    private RiskSignals() {}

    public static List<Signal> of(CollectedFeatures c) {
        boolean merchantDown = c.outageReasons().contains(ReasonCode.MERCHANT_OUTAGE), providerDown = c.outageReasons().contains(ReasonCode.PROVIDER_UNREACHABLE);
        if (c.features().isEmpty()) {
            boolean stale = c.issues().contains(ReasonCode.TELEMETRY_STALE);
            return List.of(merchantDown ? new Signal("Merchant response time", "Unavailable", "danger") : new Signal("Merchant response time", stale ? "Out of date" : "Unknown", "unknown"),
                providerDown ? new Signal("Payment provider", "Unreachable", "danger") : new Signal("Recent provider timeout rate", "Unknown", "unknown"),
                new Signal("Your connection", "Unknown", "unknown"));
        }
        var f = c.features().get();
        var merchant = merchantDown ? new Signal("Merchant response time", "Unavailable", "danger")
            : f.merchantLatencyP95Ms() > MERCHANT_SLOW_MS || f.merchantErrorRate5m() >= MERCHANT_ERROR_RATE ? new Signal("Merchant response time", "Degraded", "warning")
            : new Signal("Merchant response time", "Normal", "success");
        var provider = providerDown ? new Signal("Payment provider", "Unreachable", "danger")
            : f.providerTimeoutRate5m() == null ? new Signal("Recent provider timeout rate", "Unknown", "unknown")
            : f.providerTimeoutRate5m() >= PROVIDER_TIMEOUT_RATE ? new Signal("Recent provider timeout rate", "Elevated", "warning")
            : new Signal("Recent provider timeout rate", "Normal", "success");
        var client = f.clientRttP95Ms() > CLIENT_SLOW_MS || f.clientRequestErrorRate() >= CLIENT_ERROR_RATE
            ? new Signal("Your connection", "Unstable", "warning") : new Signal("Your connection", "Stable", "success");
        return List.of(merchant, provider, client);
    }
}
