package com.payshield.simulator.config;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("sim")
public record SimProperties(String apiKey, String adminToken, URI webhookUrl, String webhookSecret, long seed,
                            @DefaultValue("1.0") double delayScale, Duration callbackDelayMin, Duration callbackDelayMax) {
    public SimProperties {
        requireSecret("SIM_API_KEY", apiKey);
        requireSecret("PAYSHIELD_WEBHOOK_SECRET", webhookSecret);
        Objects.requireNonNull(webhookUrl, "SIM_WEBHOOK_URL must be set");
        // absent -> 1.0 via @DefaultValue; an explicit 0 / negative / NaN / Infinity is a misconfiguration, not "use the default"
        if (!Double.isFinite(delayScale) || delayScale <= 0) throw new IllegalStateException("sim.delay-scale must be a finite number > 0");
        if (callbackDelayMin == null) callbackDelayMin = Duration.ofSeconds(1);
        if (callbackDelayMax == null) callbackDelayMax = Duration.ofSeconds(3);
        if (callbackDelayMax.compareTo(callbackDelayMin) < 0) throw new IllegalStateException("sim.callback-delay-max must be >= sim.callback-delay-min");
    }
    /** Names the variable, never the value. */
    private static void requireSecret(String name, String value) {
        if (value == null || value.length() < 32) throw new IllegalStateException(name + " must be set and at least 32 characters");
    }
    /** Scales simulated delays (tests use 0.05). */
    public Duration scaled(Duration d) { return Duration.ofMillis(Math.max(1, Math.round(d.toMillis() * delayScale))); }

    /** The record default would print the API key, admin token and webhook secret. */
    @Override public String toString() {
        return "SimProperties[webhookUrl=" + webhookUrl + ", seed=" + seed + ", delayScale=" + delayScale
            + ", callbackDelay=" + callbackDelayMin + ".." + callbackDelayMax + ", secrets=<redacted>]";
    }
}
