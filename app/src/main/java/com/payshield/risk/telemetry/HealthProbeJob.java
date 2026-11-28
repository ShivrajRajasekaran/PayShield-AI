package com.payshield.risk.telemetry;

import com.payshield.payment.provider.PaymentProvider;
import java.time.Clock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Probes the merchant dependency and the provider status feed. Each probe is bounded by the adapter's timeouts. */
@Component
class HealthProbeJob {
    private final PaymentProvider provider; private final HealthWindows windows; private final Clock clock;
    HealthProbeJob(PaymentProvider provider, HealthWindows windows, Clock clock) { this.provider = provider; this.windows = windows; this.clock = clock; }

    @Scheduled(fixedDelayString = "${payshield.risk.probe-interval:5s}")
    void probe() {
        var m = provider.probeMerchant(); windows.merchant().record(clock.instant(), m.latencyMs(), m.ok());
        var p = provider.probeHealth();   windows.provider().record(clock.instant(), p.latencyMs(), p.ok());
    }
}
