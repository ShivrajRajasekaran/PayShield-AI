package com.payshield.common.web;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-key cooldown, in memory: correct for the single-instance MVP only (multi-instance needs a shared DB-backed limiter).
 * Every {@code pruneEvery}-th acquire drops the expired keys (amortised O(1)), so memory stays bounded by the keys active
 * within one window plus {@code pruneEvery}.
 */
public final class Cooldowns {
    private static final int DEFAULT_PRUNE_EVERY = 1_024;
    private final ConcurrentHashMap<UUID, Instant> last = new ConcurrentHashMap<>();
    private final AtomicLong acquires = new AtomicLong();
    private final Duration window; private final ErrorCode code; private final int pruneEvery;

    public Cooldowns(Duration window, ErrorCode code) { this(window, code, DEFAULT_PRUNE_EVERY); }

    Cooldowns(Duration window, ErrorCode code, int pruneEvery) { this.window = window; this.code = code; this.pruneEvery = pruneEvery; }

    /** @throws PayShieldException with {@code Retry-After} if {@code key} was acquired less than one window ago */
    public void acquire(UUID key, Instant now) {
        if (acquires.incrementAndGet() % pruneEvery == 0) last.values().removeIf(t -> !now.isBefore(t.plus(window)));
        last.compute(key, (k, prev) -> {
            if (prev != null && now.isBefore(prev.plus(window)))
                throw new PayShieldException(code, "Please wait a few seconds before checking again.", Duration.between(now, prev.plus(window)));
            return now;
        });
    }

    int size() { return last.size(); }
}
