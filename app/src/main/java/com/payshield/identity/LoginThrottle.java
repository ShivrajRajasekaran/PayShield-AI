package com.payshield.identity;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Brute-force brake for form sign-in, keyed by the canonical email (known or not, so the lock never reveals which accounts
 * exist). Five free failures, then a cooldown of 30 s doubling per further failure up to 15 min; success or a quiet hour
 * forgets the history. Deliberately a cooldown rather than a hard lock-out, so an attacker cannot lock a customer out for long.
 * <p>In-memory and per node: it bounds guessing on this instance; a multi-node deployment adds an edge rate limit.
 */
@Component
public class LoginThrottle {
    static final int FREE_FAILURES = 5;
    static final Duration BASE_LOCK = Duration.ofSeconds(30), MAX_LOCK = Duration.ofMinutes(15), FORGET_AFTER = Duration.ofHours(1);
    static final int MAX_TRACKED = 10_000;

    private record Entry(int failures, Instant lastFailure) {}
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Clock clock;

    public LoginThrottle(Clock clock) { this.clock = clock; }

    /** Time left before this username may try again; empty when it may try now. */
    public Optional<Duration> lockedFor(String username) {
        String key = key(username);
        Entry e = key == null ? null : entries.get(key);
        if (e == null || e.failures() < FREE_FAILURES) return Optional.empty();
        Duration left = Duration.between(clock.instant(), e.lastFailure().plus(lockFor(e.failures())));
        return left.isPositive() ? Optional.of(left) : Optional.empty();
    }

    public void recordFailure(String username) {
        String key = key(username);
        if (key == null) return;
        Instant now = clock.instant();
        entries.compute(key, (k, e) -> new Entry(e == null || !now.isBefore(e.lastFailure().plus(FORGET_AFTER)) ? 1 : e.failures() + 1, now));
        if (entries.size() > MAX_TRACKED) evict(now);
    }

    public void recordSuccess(String username) {
        String key = key(username);
        if (key != null) entries.remove(key);
    }

    int tracked() { return entries.size(); }

    private static Duration lockFor(int failures) {
        int doublings = Math.min(failures - FREE_FAILURES, 10);           // 30 s x 2^10 already exceeds the cap
        Duration d = BASE_LOCK.multipliedBy(1L << doublings);
        return d.compareTo(MAX_LOCK) > 0 ? MAX_LOCK : d;
    }

    /** Drops histories older than the forget window, then the stalest tenth if a flood of fresh names still exceeds the cap. */
    private void evict(Instant now) {
        entries.values().removeIf(e -> !now.isBefore(e.lastFailure().plus(FORGET_AFTER)));
        int excess = entries.size() - MAX_TRACKED * 9 / 10;
        if (excess > 0)
            entries.entrySet().stream().sorted(Comparator.comparing(en -> en.getValue().lastFailure())).limit(excess)
                   .map(Map.Entry::getKey).toList().forEach(entries::remove);
    }

    private static String key(String username) {
        return username == null || username.isBlank() ? null : Emails.normalise(username);
    }
}
