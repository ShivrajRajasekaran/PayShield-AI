package com.payshield.simulator.chaos.runtime;

import com.payshield.simulator.chaos.ChaosSchedule;
import com.payshield.simulator.chaos.Conditions;
import com.payshield.simulator.chaos.Episode;
import com.payshield.simulator.chaos.EpisodeType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Chaos-profile conditions: the seeded schedule (started at boot) plus episodes injected live through /sim/admin. */
public final class LiveChaos implements ConditionsSource {
    public static final Duration MAX_INJECTED = Duration.ofHours(6);
    private final ChaosSchedule seeded; private final Duration maxDuration; private final Clock clock;
    private final List<Episode> injected = new ArrayList<>();      // guarded by this
    private long nextInjectedId = -1;                               // negative: never collides with seeded ids
    private volatile ChaosSchedule combined;

    LiveChaos(ChaosSchedule seeded, Duration seededMaxDuration, Clock clock) {
        this.seeded = seeded; this.clock = clock; this.combined = seeded;
        this.maxDuration = seededMaxDuration.compareTo(MAX_INJECTED) > 0 ? seededMaxDuration : MAX_INJECTED;
    }

    /** Starts now. Callers validate duration (≤ {@link #MAX_INJECTED}) and severity ([0, 1]). */
    public synchronized Episode inject(EpisodeType type, Duration duration, double severity) {
        var e = new Episode(nextInjectedId--, type, clock.instant(), duration, severity);
        injected.add(e);
        rebuild();
        return e;
    }

    public synchronized void clearInjected() { injected.clear(); rebuild(); }

    /** Episodes not yet over (active or upcoming), earliest first. */
    public List<Episode> notEnded(Instant now) { return combined.episodes().stream().filter(e -> e.end().isAfter(now)).toList(); }

    @Override public Conditions at(Instant t) { return combined.at(t); }
    @Override public boolean live() { return true; }

    private void rebuild() {
        var all = new ArrayList<>(seeded.episodes());
        all.addAll(injected);
        combined = ChaosSchedule.of(all, maxDuration);
    }
}
