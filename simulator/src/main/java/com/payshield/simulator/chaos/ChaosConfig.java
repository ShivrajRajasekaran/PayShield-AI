package com.payshield.simulator.chaos;

import java.time.Duration;

/**
 * @param meanGapPerType        mean healthy gap between two episodes of the same type (exponential)
 * @param minDuration           episode durations are log-uniform in [min, max]
 * @param unexpectedFailureRate share of payments never confirmed whatever the conditions ("healthy, then it fails")
 */
public record ChaosConfig(Duration meanGapPerType, Duration minDuration, Duration maxDuration, double unexpectedFailureRate) {
    public static ChaosConfig defaults() { return new ChaosConfig(Duration.ofHours(3), Duration.ofMinutes(2), Duration.ofMinutes(45), 0.005); }
}
