package com.payshield.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.support.MutableClock;
import java.time.Duration;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class FixedWindowRateLimiterTest {
    final MutableClock clock = new MutableClock();
    final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(3, Duration.ofMinutes(1), clock);

    @Test void allowsUpToTheLimitThenReportsTheWaitUntilTheWindowResets() {
        IntStream.range(0, 3).forEach(i -> assertThat(limiter.tryAcquire("k")).isEmpty());
        clock.advance(Duration.ofSeconds(20));
        assertThat(limiter.tryAcquire("k")).contains(Duration.ofSeconds(40));
        clock.advance(Duration.ofSeconds(40));
        assertThat(limiter.tryAcquire("k")).isEmpty();
    }

    @Test void keysAreIndependent() {
        IntStream.range(0, 3).forEach(i -> limiter.tryAcquire("a"));
        assertThat(limiter.tryAcquire("a")).isPresent();
        assertThat(limiter.tryAcquire("b")).isEmpty();
    }

    /** Memory stays bounded by the keys active in one window: expired windows are pruned as traffic flows. */
    @Test void expiredWindowsArePruned() {
        IntStream.range(0, 5_000).forEach(i -> limiter.tryAcquire("burst-" + i));
        clock.advance(Duration.ofMinutes(2));
        IntStream.range(0, 2_048).forEach(i -> limiter.tryAcquire("later-" + (i % 10)));
        assertThat(limiter.size()).isLessThanOrEqualTo(10);
    }
}
