package com.payshield.mltraining.dataset;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.simulator.chaos.ChaosConfig;
import com.payshield.simulator.chaos.ChaosSchedule;
import com.payshield.simulator.chaos.Conditions;
import com.payshield.simulator.chaos.OutcomeModel;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.BiFunction;

/**
 * Synthetic, time-ordered payments over a virtual horizon, driven by the simulator's own chaos schedule and outcome
 * model (spec §11: labels come from simulated events, never from a risk rule).
 * <p>
 * Order per payment is what makes it leakage-free: probes up to {@code t} are recorded, the features are read, THEN the
 * outcome is sampled and handed to the observer, which only reveals it to queries after its deadline (label) or the read
 * timeout (provider timeout). Every random stream is split off the seed up front, so a longer horizon only appends.
 */
public final class DatasetGenerator {
    public static final Duration DEADLINE = Duration.ofSeconds(60);
    /** Furthest back any feature looks: the 15 min confirmation-delay window ends one deadline before t. */
    public static final Duration MAX_LOOKBACK = Duration.ofMinutes(15).plus(DEADLINE);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final long[] AMOUNTS_PAISE = {10_000, 20_000, 50_000, 100_000, 200_000};

    /**
     * @param meanInterArrival        Poisson arrivals
     * @param providerFeedMissingRate share of payments whose provider metrics are hidden (feed outage)
     */
    public record Config(long seed, Instant start, Duration horizon, Duration meanInterArrival, Duration probeInterval,
                         double providerFeedMissingRate, ChaosConfig chaos) {
        public static Config defaults(long seed) {
            return new Config(seed, Instant.parse("2026-01-05T00:00:00Z"), Duration.ofDays(14), Duration.ofSeconds(20), Duration.ofSeconds(5), 0.05, ChaosConfig.defaults());
        }
        public Config withHorizon(Duration h) { return new Config(seed, start, h, meanInterArrival, probeInterval, providerFeedMissingRate, chaos); }
    }

    public List<Example> generate(Config cfg) { return generate(cfg, (i, o) -> o); }

    /** @param outcomeOverride test hook: (payment index, sampled outcome) → outcome actually used */
    List<Example> generate(Config cfg, BiFunction<Integer, OutcomeModel.Outcome, OutcomeModel.Outcome> outcomeOverride) {
        var root = new SplittableRandom(cfg.seed());
        var schedule = ChaosSchedule.generate(root.nextLong(), cfg.start(), cfg.horizon(), cfg.chaos());
        var outcomes = new OutcomeModel(cfg.chaos());
        SplittableRandom probeRnd = root.split(), arrivalRnd = root.split(), outcomeRnd = root.split(), clientRnd = root.split();
        var obs = new TelemetryObserver(DEADLINE);
        var out = new ArrayList<Example>();
        Instant end = cfg.start().plus(cfg.horizon()), nextProbe = cfg.start();
        Instant t = cfg.start().plus(Duration.ofMinutes(5));          // warm-up: a full probe window before the first payment

        while (true) {
            t = t.plusMillis(Math.round(-Math.log(1 - arrivalRnd.nextDouble()) * cfg.meanInterArrival().toMillis()));
            if (!t.isBefore(end)) break;
            for (; !nextProbe.isAfter(t); nextProbe = nextProbe.plus(cfg.probeInterval())) {
                var c = schedule.at(nextProbe);
                obs.recordMerchant(nextProbe, 120 * c.merchantLatencyFactor() * jitter(probeRnd), probeRnd.nextDouble() >= c.merchantErrorRate());
                obs.recordProvider(nextProbe, 250 * c.providerLatencyFactor() * jitter(probeRnd), probeRnd.nextDouble() >= c.providerTimeoutRate());
            }
            var c = schedule.at(t);

            // --- features: observable at t only ---
            double[] pings = {ping(c, clientRnd), ping(c, clientRnd), ping(c, clientRnd)};
            long failed = Arrays.stream(pings).filter(Double::isNaN).count();
            double clientP95 = Arrays.stream(pings).filter(d -> !Double.isNaN(d)).max().orElse(5_000);
            boolean feedHidden = clientRnd.nextDouble() < cfg.providerFeedMissingRate();
            long amount = AMOUNTS_PAISE[clientRnd.nextInt(AMOUNTS_PAISE.length)];
            var pLat = obs.providerP95(); var pTo = obs.providerTimeoutRate5m(t); var pDel = obs.confirmationDelayRate15m(t);
            boolean missing = feedHidden || pLat.isEmpty() || pTo.isEmpty() || pDel.isEmpty();
            var features = new PaymentFeatures(clientP95, failed / 3.0, obs.merchantP95(), obs.merchantErrorRate(),
                missing ? null : pLat.getAsDouble(), missing ? null : pTo.getAsDouble(), missing ? null : pDel.getAsDouble(),
                obs.telemetryAgeMs(t), amount, t.atZone(IST).getHour());

            // --- outcome: sampled only now, revealed to LATER payments once knowable ---
            var o = outcomeOverride.apply(out.size(), outcomes.sample(c, outcomeRnd));
            boolean delayed = o.confirmationDelay() == null || o.confirmationDelay().compareTo(DEADLINE) > 0;
            out.add(new Example(t, features, delayed, c.activeEpisodeIds(), c.degraded()));
            obs.recordPayment(t, o.providerTimedOut(), delayed);
        }
        return out;
    }

    private static double jitter(SplittableRandom r) { return Math.exp(0.25 * r.nextGaussian()); }

    /** Browser→app round trip; NaN for a failed ping. */
    private static double ping(Conditions c, SplittableRandom r) { return r.nextDouble() < c.clientErrorRate() ? Double.NaN : 80 * c.clientRttFactor() * jitter(r); }
}
