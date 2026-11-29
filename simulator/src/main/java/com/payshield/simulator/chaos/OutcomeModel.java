package com.payshield.simulator.chaos;

import java.time.Duration;
import java.util.SplittableRandom;

/**
 * Samples when the merchant would hold VERIFIED confirmation for a payment initiated under given conditions.
 * Deliberately stochastic (spec §11): degraded-but-succeeds and healthy-but-fails both occur, so a label is never a
 * deterministic function of the conditions.
 */
public final class OutcomeModel {
    /**
     * @param confirmationDelay null = never confirmed
     * @param callbackLost      the webhook never arrives; only reconciliation polling finds the result
     * @param providerTimedOut  the initiation reply came after the merchant's read timeout
     */
    public record Outcome(Duration confirmationDelay, boolean callbackLost, boolean providerTimedOut) {}

    private final ChaosConfig cfg;
    public OutcomeModel(ChaosConfig cfg) { this.cfg = cfg; }

    public Outcome sample(Conditions c, SplittableRandom rnd) {
        if (rnd.nextDouble() < cfg.unexpectedFailureRate()) return new Outcome(null, false, false);
        double seconds = Math.exp(Math.log(2.0) + 0.5 * rnd.nextGaussian()) * c.providerLatencyFactor();   // median 2 s
        boolean timedOut = rnd.nextDouble() < c.providerTimeoutRate();
        if (timedOut) seconds += 30 + rnd.nextDouble() * 90;
        boolean lost = rnd.nextDouble() < c.callbackLossRate() || rnd.nextDouble() < c.merchantErrorRate() * 0.5;
        if (lost) seconds = Math.max(seconds, 60 + rnd.nextDouble() * 60);
        return new Outcome(Duration.ofMillis(Math.round(seconds * 1000)), lost, timedOut);
    }
}
