package com.payshield.risk.telemetry;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.OptionalDouble;

/** Thread-safe rolling window of probe samples. Empty is NOT healthy: callers get an empty Optional or MAX_VALUE age. */
public final class HealthWindow {
    private record Sample(Instant at, long latencyMs, boolean ok) {}
    private final Deque<Sample> samples = new ArrayDeque<>();
    private final Duration retention;

    public HealthWindow(Duration retention) { this.retention = retention; }

    public synchronized void record(Instant at, long latencyMs, boolean ok) {
        samples.addLast(new Sample(at, latencyMs, ok));
        while (samples.peekFirst().at().isBefore(at.minus(retention))) samples.removeFirst();
    }

    /** Nearest-rank p95 over the retention window. */
    public synchronized OptionalDouble p95LatencyMs(Instant now) {
        long[] xs = samples.stream().filter(s -> !s.at().isBefore(now.minus(retention))).mapToLong(Sample::latencyMs).sorted().toArray();
        return xs.length == 0 ? OptionalDouble.empty() : OptionalDouble.of(xs[(int) Math.ceil(0.95 * xs.length) - 1]);
    }

    public synchronized OptionalDouble errorRate(Instant now, Duration window) {
        var xs = samples.stream().filter(s -> !s.at().isBefore(now.minus(window))).toList();
        return xs.isEmpty() ? OptionalDouble.empty() : OptionalDouble.of(xs.stream().filter(s -> !s.ok()).count() / (double) xs.size());
    }

    public synchronized int consecutiveFailures() {
        int n = 0;
        for (var it = samples.descendingIterator(); it.hasNext() && !it.next().ok(); ) n++;
        return n;
    }

    public synchronized long ageMs(Instant now) { return samples.isEmpty() ? Long.MAX_VALUE : Duration.between(samples.peekLast().at(), now).toMillis(); }

    public synchronized void clear() { samples.clear(); }
}
