package com.payshield.risk;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.risk.telemetry.ClientProbe;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Screen 2's pre-payment health check (spec §14). Owner-scoped like every /topups/{id} route. */
@RestController
class RiskApiController {
    record RiskRequest(ClientProbe clientProbe) {}
    record Reason(String code, String label) {}
    /** riskIndex is a 0–100 index (the calibrated delay probability × 100 for model versions), null when UNKNOWN or blocked. */
    record RiskView(UUID assessmentId, UUID intentId, Integer riskIndex, RiskLevel level, boolean hardOutage, List<Reason> reasons,
                    String recommendation, Gate gate, String modelVersion, boolean telemetryComplete, long expiresInSeconds,
                    List<RiskSignals.Signal> signals) {}

    private final RiskService risk; private final Clock clock;
    RiskApiController(RiskService risk, Clock clock) { this.risk = risk; this.clock = clock; }

    @PostMapping("/api/v1/topups/{id}/risk")
    ResponseEntity<RiskView> assess(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id, @RequestBody(required = false) RiskRequest body) {
        var r = risk.assess(me.id(), id, body == null ? null : body.clientProbe());
        var a = r.assessment();
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(new RiskView(a.id(), a.intentId(), a.riskIndex(),
            a.level(), a.hardOutage(), a.reasons().stream().map(c -> new Reason(c.name(), c.label)).toList(), a.gate().recommendation, a.gate(),
            a.modelVersion(), a.telemetryComplete(), Math.max(0, Duration.between(clock.instant(), a.expiresAt()).toSeconds()), r.signals()));
    }

    /** Target of the browser's RTT probe (Screen 2): no body, never cached. */
    @GetMapping("/api/v1/client-health/ping")
    ResponseEntity<Void> ping() { return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build(); }
}
