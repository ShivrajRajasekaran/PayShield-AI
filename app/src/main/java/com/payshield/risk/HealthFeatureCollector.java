package com.payshield.risk;

import com.payshield.payment.PaymentProperties;
import com.payshield.risk.telemetry.ClientProbe;
import com.payshield.risk.telemetry.HealthWindow;
import com.payshield.risk.telemetry.HealthWindows;
import com.payshield.risk.telemetry.ProviderOutcomeStats;
import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.ReasonCode;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Builds the pre-payment features from what is observable NOW, flagging missing/stale telemetry instead of guessing. */
@Component
public class HealthFeatureCollector {
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final HealthWindows windows; private final ProviderOutcomeStats stats; private final RiskProperties props; private final PaymentProperties payment;

    HealthFeatureCollector(HealthWindows windows, ProviderOutcomeStats stats, RiskProperties props, PaymentProperties payment) {
        this.windows = windows; this.stats = stats; this.props = props; this.payment = payment;
    }

    public CollectedFeatures collect(long amountPaise, ClientProbe client, Instant now) {
        var outage = outageReasons(now);
        var m = windows.merchant(); var p = windows.provider();
        var issues = new LinkedHashSet<ReasonCode>();
        long age = m.ageMs(now);
        if (age == Long.MAX_VALUE) issues.add(ReasonCode.TELEMETRY_MISSING);
        else if (age > props.telemetryStaleAfter().toMillis()) issues.add(ReasonCode.TELEMETRY_STALE);
        if (client == null || client.attempts() == 0) issues.add(ReasonCode.TELEMETRY_MISSING);

        var raw = new LinkedHashMap<String, Object>();
        raw.put("merchantAgeMs", age == Long.MAX_VALUE ? null : age);
        raw.put("clientAttempts", client == null ? 0 : client.attempts());
        if (!issues.isEmpty()) return new CollectedFeatures(Optional.empty(), List.copyOf(issues), !outage.isEmpty(), outage, raw);

        boolean providerFresh = p.ageMs(now) <= props.telemetryStaleAfter().toMillis();
        var pLatency = p.p95LatencyMs(now);
        Double pLat = providerFresh && pLatency.isPresent() ? pLatency.getAsDouble() : null;
        var pTo = stats.timeoutRate5m(now); var pDel = stats.confirmationDelayRate15m(now, payment.confirmationDeadline());
        // a probe with no successful sample is as slow as the client's own timeout
        double clientP95 = client.samplesMs().stream().mapToLong(Long::longValue).max().orElse(30_000);
        var f = new PaymentFeatures(clientP95, client.failures() / (double) client.attempts(),
            m.p95LatencyMs(now).orElseThrow(), m.errorRate(now, Duration.ofMinutes(5)).orElse(0),
            pLat, pTo.isPresent() ? pTo.getAsDouble() : null, pDel.isPresent() ? pDel.getAsDouble() : null,
            age, amountPaise, now.atZone(IST).getHour());
        raw.put("features", f);
        return new CollectedFeatures(Optional.of(f), List.of(), !outage.isEmpty(), outage, raw);
    }

    /** Cheap revalidation at pay time (no model, no I/O): D3 hard-outage rules on the probe windows only. */
    public boolean hardOutageNow(Instant now) { return !outageReasons(now).isEmpty(); }

    private List<ReasonCode> outageReasons(Instant now) {
        var ho = props.hardOutage();
        HealthWindow m = windows.merchant(), p = windows.provider();
        var out = new ArrayList<ReasonCode>();
        boolean merchantFresh = m.ageMs(now) < ho.window().toMillis();
        if (m.consecutiveFailures() >= ho.consecutiveFailures() || merchantFresh && m.errorRate(now, ho.window()).orElse(0) >= ho.errorRate())
            out.add(ReasonCode.MERCHANT_OUTAGE);
        if (p.consecutiveFailures() >= ho.consecutiveFailures()) out.add(ReasonCode.PROVIDER_UNREACHABLE);
        return List.copyOf(out);
    }
}
