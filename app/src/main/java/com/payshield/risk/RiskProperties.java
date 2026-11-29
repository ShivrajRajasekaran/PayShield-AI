package com.payshield.risk;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * D3 parameters. Bands were re-tuned on the VALIDATION split in Week 2 (docs/evaluation-results.md): the index is the
 * calibrated delay probability × 100, so HIGH means "≥ 30 % chance this confirmation misses the 60 s deadline".
 */
@ConfigurationProperties("payshield.risk")
public record RiskProperties(Duration assessmentTtl, Duration telemetryStaleAfter, Duration recheckCooldown, Duration inferenceBudget,
                             Bands bands, HardOutage hardOutage, Duration probeInterval, String modelLocation) {
    public record Bands(int mediumFrom, int highFrom) {}
    public record HardOutage(int consecutiveFailures, double errorRate, Duration window) {}

    public RiskProperties {
        if (assessmentTtl == null) assessmentTtl = Duration.ofSeconds(30);
        if (telemetryStaleAfter == null) telemetryStaleAfter = Duration.ofSeconds(15);
        if (recheckCooldown == null) recheckCooldown = Duration.ofSeconds(5);
        if (inferenceBudget == null) inferenceBudget = Duration.ofMillis(250);
        if (bands == null) bands = new Bands(10, 30);
        if (hardOutage == null) hardOutage = new HardOutage(3, 0.5, Duration.ofSeconds(60));
        if (probeInterval == null) probeInterval = Duration.ofSeconds(5);
        if (modelLocation == null) modelLocation = "classpath:models/risk-lr-v1/";
        if (bands.mediumFrom() <= 0 || bands.highFrom() <= bands.mediumFrom() || bands.highFrom() > 100)
            throw new IllegalStateException("payshield.risk.bands must satisfy 0 < medium-from < high-from <= 100");
    }
}
