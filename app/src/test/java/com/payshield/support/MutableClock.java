package com.payshield.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** Controllable clock for ITs: frozen until {@link #advance}; {@link IntegrationTestBase} resets it before each test. */
public class MutableClock extends Clock {
    /** Microsecond precision, like TIMESTAMPTZ: a value written and read back compares equal (no sub-µs rounding flakes). */
    private volatile Instant now = wallClock();
    public void reset() { now = wallClock(); }
    private static Instant wallClock() { return Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS); }
    public void advance(Duration d) { now = now.plus(d); }
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return now; }
}
