package com.payshield.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class LoginThrottleTest {
    static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");
    final MutableClock clock = new MutableClock();
    final LoginThrottle throttle = new LoginThrottle(clock);

    void fail(String user, int times) { IntStream.range(0, times).forEach(i -> throttle.recordFailure(user)); }

    @Test void theFirstFiveFailuresAreFree() {
        fail("a@payshield.test", LoginThrottle.FREE_FAILURES - 1);
        assertThat(throttle.lockedFor("a@payshield.test")).isEmpty();
    }

    @Test void theFifthFailureLocksForThirtySecondsThenExpires() {
        fail("a@payshield.test", LoginThrottle.FREE_FAILURES);
        assertThat(throttle.lockedFor("a@payshield.test")).contains(Duration.ofSeconds(30));
        clock.advance(Duration.ofSeconds(30));
        assertThat(throttle.lockedFor("a@payshield.test")).isEmpty();
    }

    @Test void eachFurtherFailureDoublesTheLockUpToFifteenMinutes() {
        fail("a@payshield.test", LoginThrottle.FREE_FAILURES + 1);
        assertThat(throttle.lockedFor("a@payshield.test")).contains(Duration.ofSeconds(60));
        fail("a@payshield.test", 20);
        assertThat(throttle.lockedFor("a@payshield.test")).contains(LoginThrottle.MAX_LOCK);
    }

    /** Same canonical form as login: a padded, upper-case variant is the same account, not a fresh budget. */
    @Test void keysAreNormalisedLikeLogin() {
        fail(" A@PayShield.Test ", LoginThrottle.FREE_FAILURES);
        assertThat(throttle.lockedFor("a@payshield.test")).isPresent();
    }

    @Test void successForgetsPastFailures() {
        fail("a@payshield.test", LoginThrottle.FREE_FAILURES - 1);
        throttle.recordSuccess("a@payshield.test");
        fail("a@payshield.test", LoginThrottle.FREE_FAILURES - 1);
        assertThat(throttle.lockedFor("a@payshield.test")).isEmpty();
    }

    @Test void failuresAreForgottenAfterAQuietHour() {
        fail("a@payshield.test", LoginThrottle.FREE_FAILURES - 1);
        clock.advance(LoginThrottle.FORGET_AFTER);
        fail("a@payshield.test", 1);
        assertThat(throttle.lockedFor("a@payshield.test")).isEmpty();
    }

    @Test void accountsAreIndependent() {
        fail("a@payshield.test", LoginThrottle.FREE_FAILURES);
        assertThat(throttle.lockedFor("b@payshield.test")).isEmpty();
    }

    /** Memory is bounded: a flood of distinct usernames evicts the stalest entries instead of growing without limit. */
    @Test void trackingIsBounded() {
        IntStream.range(0, LoginThrottle.MAX_TRACKED + 50).forEach(i -> { clock.advance(Duration.ofMillis(1)); throttle.recordFailure("u" + i + "@x.test"); });
        assertThat(throttle.tracked()).isLessThanOrEqualTo(LoginThrottle.MAX_TRACKED);
    }

    @Test void nullOrBlankUsernamesAreIgnored() {
        throttle.recordFailure(null);
        throttle.recordFailure("  ");
        assertThat(throttle.lockedFor(null)).isEmpty();
        assertThat(throttle.tracked()).isZero();
    }

    static final class MutableClock extends Clock {
        Instant now = T0;
        void advance(Duration d) { now = now.plus(d); }
        @Override public Instant instant() { return now; }
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
    }
}
