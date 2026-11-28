package com.payshield.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class CooldownsTest {
    static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");
    static final Duration WINDOW = Duration.ofSeconds(5);

    @Test void secondAcquireWithinTheWindowIsRefusedWithTheRemainingWait() {
        var c = new Cooldowns(WINDOW, ErrorCode.STATUS_CHECK_TOO_SOON);
        var key = UUID.randomUUID();
        c.acquire(key, T0);
        assertThatThrownBy(() -> c.acquire(key, T0.plusSeconds(2)))
            .isInstanceOfSatisfying(PayShieldException.class, e -> {
                assertThat(e.code()).isEqualTo(ErrorCode.STATUS_CHECK_TOO_SOON);
                assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(3));
            });
        c.acquire(UUID.randomUUID(), T0.plusSeconds(2));                      // keys are independent
        c.acquire(key, T0.plus(WINDOW));                                      // allowed again once the window has passed
    }

    @Test void refusedAcquireDoesNotExtendTheWindow() {
        var c = new Cooldowns(WINDOW, ErrorCode.STATUS_CHECK_TOO_SOON);
        var key = UUID.randomUUID();
        c.acquire(key, T0);
        assertThatThrownBy(() -> c.acquire(key, T0.plusSeconds(4))).isInstanceOf(PayShieldException.class);
        c.acquire(key, T0.plusSeconds(5));
    }

    /** Pruning is amortised (every N acquires) and drops only expired keys, so memory stays bounded by the active keys. */
    @Test void expiredKeysArePrunedPeriodically() {
        var c = new Cooldowns(WINDOW, ErrorCode.STATUS_CHECK_TOO_SOON, 10);
        IntStream.range(0, 100).forEach(i -> c.acquire(UUID.randomUUID(), T0));
        assertThat(c.size()).isEqualTo(100);                                   // all still inside their window
        var later = T0.plus(WINDOW);
        IntStream.range(0, 10).forEach(i -> c.acquire(UUID.randomUUID(), later));
        assertThat(c.size()).isEqualTo(10);                                    // prune on the 110th acquire kept 9 live + the new key
    }
}
