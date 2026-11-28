package com.payshield.simulator.api;

import com.payshield.simulator.chaos.Conditions;
import com.payshield.simulator.chaos.Episode;
import com.payshield.simulator.chaos.EpisodeType;
import com.payshield.simulator.chaos.runtime.LiveChaos;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Fault control (D4): chaos profile only, behind X-Sim-Admin-Token ({@code AdminTokenFilter}). */
@RestController
@Profile("chaos")
@RequestMapping("/sim/admin")
class AdminController {
    record InjectRequest(@NotNull EpisodeType type, @NotNull Duration duration, @NotNull @DecimalMin("0.0") @DecimalMax("1.0") Double severity) {}
    record ConditionsView(Instant at, boolean degraded, Conditions conditions) {}
    /** The pure chaos records carry no JSON annotations, so the derived end instant is added here. */
    record EpisodeView(long id, EpisodeType type, Instant start, Instant end, Duration duration, double severity) {
        static EpisodeView of(Episode e) { return new EpisodeView(e.id(), e.type(), e.start(), e.end(), e.duration(), e.severity()); }
    }

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);
    private final LiveChaos chaos; private final Clock clock;
    AdminController(LiveChaos chaos, Clock clock) { this.chaos = chaos; this.clock = clock; }

    @GetMapping("/episodes") List<EpisodeView> episodes() { return chaos.notEnded(clock.instant()).stream().map(EpisodeView::of).toList(); }

    @GetMapping("/conditions") ConditionsView conditions() {
        var now = clock.instant(); var c = chaos.at(now);
        return new ConditionsView(now, c.degraded(), c);
    }

    @PostMapping("/episodes")
    ResponseEntity<?> inject(@Valid @RequestBody InjectRequest r) {
        if (r.duration().compareTo(Duration.ofSeconds(1)) < 0 || r.duration().compareTo(LiveChaos.MAX_INJECTED) > 0)
            return ResponseEntity.badRequest().body(Map.of("error", "DURATION_OUT_OF_RANGE"));
        var e = chaos.inject(r.type(), r.duration(), r.severity());
        log.info("chaos episode injected id={} type={} duration={} severity={}", e.id(), e.type(), e.duration(), e.severity());
        return ResponseEntity.status(HttpStatus.CREATED).body(EpisodeView.of(e));
    }

    @DeleteMapping("/episodes")
    ResponseEntity<Void> clear() {
        chaos.clearInjected();
        log.info("chaos injected episodes cleared");
        return ResponseEntity.noContent().build();
    }
}
