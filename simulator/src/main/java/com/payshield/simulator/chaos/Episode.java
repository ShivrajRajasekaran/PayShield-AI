package com.payshield.simulator.chaos;

import java.time.Duration;
import java.time.Instant;

/** One incident: active on [start, start + duration). Severity in [0, 1] scales its effect. */
public record Episode(long id, EpisodeType type, Instant start, Duration duration, double severity) {
    public Instant end() { return start.plus(duration); }
    public boolean activeAt(Instant t) { return !t.isBefore(start) && t.isBefore(end()); }
}
