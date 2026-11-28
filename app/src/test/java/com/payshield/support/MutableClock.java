package com.payshield.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** Controllable clock for ITs: frozen until {@link #advance}; {@link IntegrationTestBase} resets it before each test. */
public class MutableClock extends Clock {
    private volatile Instant now = Instant.now();
    public void reset() { now = Instant.now(); }
    public void advance(Duration d) { now = now.plus(d); }
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return now; }
}
