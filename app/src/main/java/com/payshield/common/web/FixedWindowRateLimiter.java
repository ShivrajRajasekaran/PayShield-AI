package com.payshield.common.web;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * At most {@code limit} acquisitions per key per fixed window, in memory. Like {@link Cooldowns} it is per instance (the
 * deployment runs one) and prunes expired windows every {@value #PRUNE_EVERY} acquisitions, so memory is bounded by the keys
 * active within one window.
 */
public final class FixedWindowRateLimiter {
    private static final int PRUNE_EVERY = 1_024;
    private record Window(Instant start, int count) {}
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong acquires = new AtomicLong();
    private final int limit; private final Duration window; private final Clock clock;

    public FixedWindowRateLimiter(int limit, Duration window, Clock clock) {
        if (limit < 1 || !window.isPositive()) throw new IllegalArgumentException("limit must be >= 1 and window positive");
        this.limit = limit; this.window = window; this.clock = clock;
    }

    /** @return empty when allowed (and counted); otherwise how long until this key's window resets */
    public Optional<Duration> tryAcquire(String key) {
        Instant now = clock.instant();
        if (acquires.incrementAndGet() % PRUNE_EVERY == 0) windows.values().removeIf(w -> !now.isBefore(w.start().plus(window)));
        var w = windows.compute(key, (k, prev) -> prev == null || !now.isBefore(prev.start().plus(window))
            ? new Window(now, 1)
            : new Window(prev.start(), prev.count() == Integer.MAX_VALUE ? prev.count() : prev.count() + 1));
        return w.count() <= limit ? Optional.empty() : Optional.of(Duration.between(now, w.start().plus(window)));
    }

    int size() { return windows.size(); }
}
