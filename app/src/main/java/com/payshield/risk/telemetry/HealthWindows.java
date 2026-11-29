package com.payshield.risk.telemetry;

import java.time.Duration;
import org.springframework.stereotype.Component;

/** In memory by design: after a restart the app reports UNKNOWN until fresh probes arrive, which is the truthful answer. */
@Component
public class HealthWindows {
    private final HealthWindow merchant = new HealthWindow(Duration.ofMinutes(5)), provider = new HealthWindow(Duration.ofMinutes(5));
    public HealthWindow merchant() { return merchant; }
    public HealthWindow provider() { return provider; }
    public void clear() { merchant.clear(); provider.clear(); }
}
