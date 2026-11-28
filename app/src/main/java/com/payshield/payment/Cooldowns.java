package com.payshield.payment;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-key cooldown, in memory: correct for the single-instance MVP only (multi-instance needs a shared DB-backed limiter).
 * Expired entries are pruned once the map grows, so it stays bounded by the keys active within one window.
 */
final class Cooldowns {
    private static final int PRUNE_AT = 10_000;
    private final ConcurrentHashMap<UUID, Instant> last = new ConcurrentHashMap<>();
    private final Duration window; private final ErrorCode code;

    Cooldowns(Duration window, ErrorCode code) { this.window = window; this.code = code; }

    /** @throws PayShieldException with {@code Retry-After} if {@code key} was acquired less than one window ago */
    void acquire(UUID key, Instant now) {
        if (last.size() > PRUNE_AT) last.values().removeIf(t -> !now.isBefore(t.plus(window)));
        last.compute(key, (k, prev) -> {
            if (prev != null && now.isBefore(prev.plus(window)))
                throw new PayShieldException(code, "Please wait a few seconds before checking again.", Duration.between(now, prev.plus(window)));
            return now;
        });
    }
}
