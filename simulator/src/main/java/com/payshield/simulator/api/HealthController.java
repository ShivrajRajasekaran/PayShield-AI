package com.payshield.simulator.api;

import java.util.Map;
import org.springframework.web.bind.annotation.*;

/** Provider status feed and simulated merchant dependency. Degraded by chaos episodes in Task 2.2. */
@RestController
@RequestMapping("/sim/v1")
class HealthController {
    @GetMapping("/health") Map<String, String> providerHealth() { return Map.of("status", "UP"); }
    @GetMapping("/merchant/ping") Map<String, String> merchantPing() { return Map.of("status", "UP"); }
}
