package com.payshield.risk.telemetry;

import java.util.List;

/** Browser-measured round trips to /api/v1/client-health/ping. Untrusted input: clamped on construction. */
public record ClientProbe(List<Long> samplesMs, int failures, int attempts) {
    public ClientProbe {
        samplesMs = samplesMs == null ? List.of() : samplesMs.stream().filter(v -> v != null).limit(10).map(v -> Math.clamp(v, 0L, 30_000L)).toList();
        attempts = Math.clamp(attempts, 0, 10);
        failures = Math.clamp(failures, 0, attempts);
    }
}
