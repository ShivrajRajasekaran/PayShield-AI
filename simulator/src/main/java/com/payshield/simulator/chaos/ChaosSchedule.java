package com.payshield.simulator.chaos;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;

/** A seeded, immutable timeline of possibly overlapping episodes, and the conditions they produce at any instant. */
public final class ChaosSchedule {
    private static final long IDS_PER_TYPE = 100_000;
    private static final Comparator<Episode> ORDER = Comparator.comparing(Episode::start).thenComparingLong(Episode::id);
    private final List<Episode> episodes;     // sorted by start
    private final Duration maxDuration;       // bounds the backwards scan in at()

    private ChaosSchedule(List<Episode> episodes, Duration maxDuration) {
        var sorted = new ArrayList<>(episodes);
        sorted.sort(ORDER);
        this.episodes = List.copyOf(sorted);
        this.maxDuration = maxDuration;
    }

    /**
     * Each type gets its own generator split off the seed, and its own id range, so a longer horizon only appends
     * episodes: everything before the old horizon stays identical (ids included).
     */
    public static ChaosSchedule generate(long seed, Instant start, Duration horizon, ChaosConfig cfg) {
        var root = new SplittableRandom(seed);
        var list = new ArrayList<Episode>();
        Instant end = start.plus(horizon);
        double lo = Math.log(cfg.minDuration().toMillis()), hi = Math.log(cfg.maxDuration().toMillis());
        for (var type : EpisodeType.values()) {
            var rnd = root.split();
            long n = 0;
            for (var t = start; ; ) {
                t = t.plusMillis(Math.round(-Math.log(1 - rnd.nextDouble()) * cfg.meanGapPerType().toMillis()));
                if (!t.isBefore(end)) break;
                long durMs = Math.round(Math.exp(lo + rnd.nextDouble() * (hi - lo)));
                list.add(new Episode(type.ordinal() * IDS_PER_TYPE + n++, type, t, Duration.ofMillis(durMs), 0.2 + 0.8 * rnd.nextDouble()));
                t = t.plusMillis(durMs);
            }
        }
        return new ChaosSchedule(list, cfg.maxDuration());
    }

    /** @param maxDuration at least the longest episode's duration */
    public static ChaosSchedule of(List<Episode> episodes, Duration maxDuration) { return new ChaosSchedule(episodes, maxDuration); }

    public List<Episode> episodes() { return episodes; }

    public Conditions at(Instant t) {
        double mLat = 1, mErr = Conditions.HEALTHY.merchantErrorRate(), pLat = 1, pTo = Conditions.HEALTHY.providerTimeoutRate();
        double cb = Conditions.HEALTHY.callbackLossRate(), cRtt = 1, cErr = Conditions.HEALTHY.clientErrorRate();
        var active = new ArrayList<Long>();
        Instant earliest = t.minus(maxDuration);
        for (var e : episodes) {
            if (e.start().isAfter(t)) break;
            if (e.start().isBefore(earliest) || !e.activeAt(t)) continue;
            active.add(e.id());
            double s = e.severity();
            switch (e.type()) {
                case MERCHANT_LATENCY -> mLat *= 1 + 9 * s;
                case MERCHANT_ERRORS -> mErr = Math.max(mErr, 0.6 * s);
                case PROVIDER_LATENCY -> pLat *= 1 + 9 * s;
                case PROVIDER_TIMEOUT_BURST -> pTo = Math.max(pTo, 0.5 * s);
                case CALLBACK_LOSS -> cb = Math.max(cb, 0.7 * s);
                case CLIENT_NETWORK -> { cRtt *= 1 + 14 * s; cErr = Math.max(cErr, 0.4 * s); }
            }
        }
        return active.isEmpty() ? Conditions.HEALTHY : new Conditions(mLat, mErr, pLat, pTo, cb, cRtt, cErr, active);
    }
}
