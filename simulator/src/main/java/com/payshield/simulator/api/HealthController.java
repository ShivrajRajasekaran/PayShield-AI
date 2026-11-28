package com.payshield.simulator.api;

import com.payshield.simulator.chaos.Conditions;
import com.payshield.simulator.chaos.runtime.ConditionsSource;
import com.payshield.simulator.config.SimProperties;
import java.time.Clock;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.function.ToDoubleFunction;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Health probes the merchant polls. Outside the chaos profile they answer UP at once (deterministic); under chaos each
 * takes base latency × the current factor × log-normal jitter (capped at 5 s) and fails at the current error rate.
 */
@RestController
@RequestMapping("/sim/v1")
class HealthController {
    private static final Map<String, String> UP = Map.of("status", "UP"), DOWN = Map.of("status", "DOWN");
    private final ConditionsSource conditions; private final Clock clock;
    private final SplittableRandom random;     // guarded by itself

    HealthController(ConditionsSource conditions, Clock clock, SimProperties props) {
        this.conditions = conditions; this.clock = clock; this.random = new SplittableRandom(props.seed() ^ 0x5EED_5EEDL);     // its own stream: probes never perturb payment draws
    }

    /** Provider status feed. */
    @GetMapping("/health")
    ResponseEntity<Map<String, String>> providerHealth() { return probe(250, Conditions::providerLatencyFactor, Conditions::providerTimeoutRate); }

    /** Simulated merchant dependency. */
    @GetMapping("/merchant/ping")
    ResponseEntity<Map<String, String>> merchantPing() { return probe(120, Conditions::merchantLatencyFactor, Conditions::merchantErrorRate); }

    /**
     * Simulated customer network path (CLIENT_NETWORK episodes). The app's own browser→app RTT cannot be degraded from
     * here; this gives demos and the app's telemetry a client-path signal that chaos can actually move.
     */
    @GetMapping("/client/ping")
    ResponseEntity<Map<String, String>> clientPing() { return probe(80, Conditions::clientRttFactor, Conditions::clientErrorRate); }

    private ResponseEntity<Map<String, String>> probe(double baseMs, ToDoubleFunction<Conditions> latencyFactor, ToDoubleFunction<Conditions> errorRate) {
        if (!conditions.live()) return ResponseEntity.ok(UP);
        var c = conditions.at(clock.instant());
        double jitter, draw;
        synchronized (random) { jitter = Math.exp(0.25 * random.nextGaussian()); draw = random.nextDouble(); }
        try { Thread.sleep(Math.min(5_000, Math.round(baseMs * latencyFactor.applyAsDouble(c) * jitter))); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return draw < errorRate.applyAsDouble(c) ? ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(DOWN) : ResponseEntity.ok(UP);
    }
}
