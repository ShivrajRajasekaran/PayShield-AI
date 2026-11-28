package com.payshield.mltraining.dataset;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.OptionalDouble;
import java.util.function.Predicate;

/**
 * The merchant's rolling telemetry in virtual time, strictly causal: a query at {@code t} only sees what the merchant
 * could know at {@code t}.
 * <ul>
 *   <li>probes: samples in the last 5 min (callers record probes up to {@code t} before querying)</li>
 *   <li>provider timeout rate: initiations in [t−5m, t−3s], since a timeout is known once the 3 s read timeout passes</li>
 *   <li>confirmation-delay rate: initiations in [t−15m−deadline, t−deadline], since a label is known once its deadline passes</li>
 * </ul>
 * Provider-side figures need at least {@value #MIN_OBSERVATIONS} observations, otherwise they are reported missing.
 */
public final class TelemetryObserver {
    static final int MIN_OBSERVATIONS = 5;
    private static final Duration PROBE_WINDOW = Duration.ofMinutes(5), TIMEOUT_WINDOW = Duration.ofMinutes(5), DELAY_WINDOW = Duration.ofMinutes(15);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(3);

    private record Probe(Instant at, double latencyMs, boolean ok) {}
    private record Paid(Instant at, boolean timedOut, boolean delayed) {}

    private final Deque<Probe> merchant = new ArrayDeque<>(), provider = new ArrayDeque<>();
    private final Deque<Paid> payments = new ArrayDeque<>();
    private final Duration deadline;
    private Instant lastMerchantProbe = Instant.EPOCH;

    public TelemetryObserver(Duration deadline) { this.deadline = deadline; }

    public void recordMerchant(Instant at, double ms, boolean ok) { add(merchant, new Probe(at, ms, ok)); lastMerchantProbe = at; }
    public void recordProvider(Instant at, double ms, boolean ok) { add(provider, new Probe(at, ms, ok)); }

    /** The outcome is stored now but only becomes visible to queries once it would be known (see the class comment). */
    public void recordPayment(Instant at, boolean timedOut, boolean delayed) {
        payments.addLast(new Paid(at, timedOut, delayed));
        Instant keepFrom = at.minus(DELAY_WINDOW).minus(deadline).minusSeconds(5);
        while (payments.peekFirst().at().isBefore(keepFrom)) payments.removeFirst();
    }

    public double merchantP95() { return p95(merchant); }
    public double merchantErrorRate() { return merchant.isEmpty() ? 0 : merchant.stream().filter(p -> !p.ok()).count() / (double) merchant.size(); }
    public OptionalDouble providerP95() { return provider.size() < MIN_OBSERVATIONS ? OptionalDouble.empty() : OptionalDouble.of(p95(provider)); }
    public long telemetryAgeMs(Instant t) { return Duration.between(lastMerchantProbe, t).toMillis(); }

    public OptionalDouble providerTimeoutRate5m(Instant t) { return rate(t.minus(TIMEOUT_WINDOW), t.minus(READ_TIMEOUT), Paid::timedOut); }

    public OptionalDouble confirmationDelayRate15m(Instant t) {
        Instant to = t.minus(deadline);
        return rate(to.minus(DELAY_WINDOW), to, Paid::delayed);
    }

    private OptionalDouble rate(Instant from, Instant to, Predicate<Paid> hit) {
        long n = 0, hits = 0;
        for (var p : payments) {
            if (p.at().isBefore(from) || p.at().isAfter(to)) continue;
            n++;
            if (hit.test(p)) hits++;
        }
        return n < MIN_OBSERVATIONS ? OptionalDouble.empty() : OptionalDouble.of(hits / (double) n);
    }

    private static void add(Deque<Probe> q, Probe p) {
        q.addLast(p);
        while (q.peekFirst().at().isBefore(p.at().minus(PROBE_WINDOW))) q.removeFirst();
    }

    /** Nearest-rank p95. */
    private static double p95(Deque<Probe> q) {
        if (q.isEmpty()) return 0;
        double[] xs = q.stream().mapToDouble(Probe::latencyMs).sorted().toArray();
        return xs[(int) Math.ceil(0.95 * xs.length) - 1];
    }
}
