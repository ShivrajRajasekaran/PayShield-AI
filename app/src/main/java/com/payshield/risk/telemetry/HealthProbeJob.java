package com.payshield.risk.telemetry;

import com.payshield.payment.provider.PaymentProviders;
import java.time.Clock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Probes the merchant dependency and the status feed of the provider new payments go to (the one the health check speaks
 * for). Each probe is bounded by the adapter's timeouts.
 */
@Component
class HealthProbeJob {
    private final PaymentProviders providers; private final HealthWindows windows; private final Clock clock;
    HealthProbeJob(PaymentProviders providers, HealthWindows windows, Clock clock) { this.providers = providers; this.windows = windows; this.clock = clock; }

    @Scheduled(fixedDelayString = "${payshield.risk.probe-interval:5s}")
    void probe() {
        var provider = providers.forNewPayments();
        var m = provider.probeMerchant(); windows.merchant().record(clock.instant(), m.latencyMs(), m.ok());
        var p = provider.probeHealth();   windows.provider().record(clock.instant(), p.latencyMs(), p.ok());
    }
}
