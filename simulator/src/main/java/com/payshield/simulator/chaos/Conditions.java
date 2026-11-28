package com.payshield.simulator.chaos;

import java.util.List;

/**
 * Ground-truth operating conditions at one instant: latency multipliers (1 = normal) and failure rates per request.
 * Simulation-only: the app never sees these, it only observes their effect on probes, replies and callbacks.
 */
public record Conditions(double merchantLatencyFactor, double merchantErrorRate, double providerLatencyFactor, double providerTimeoutRate,
                         double callbackLossRate, double clientRttFactor, double clientErrorRate, List<Long> activeEpisodeIds) {
    public static final Conditions HEALTHY = new Conditions(1, 0.002, 1, 0.002, 0.002, 1, 0.01, List.of());
    public Conditions { activeEpisodeIds = List.copyOf(activeEpisodeIds); }
    public boolean degraded() { return !activeEpisodeIds.isEmpty(); }
}
