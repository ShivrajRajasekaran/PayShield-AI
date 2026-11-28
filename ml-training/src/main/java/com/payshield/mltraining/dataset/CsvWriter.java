package com.payshield.mltraining.dataset;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Raw (unencoded) examples for inspection. Feature columns use the spec §11 names; missing provider metrics are empty
 * cells, never 0. After the label, {@code episode_ids} is grouping metadata only (';'-separated), not a feature.
 */
public final class CsvWriter {
    public static final List<String> FEATURE_COLUMNS = List.of("client_rtt_p95_ms", "client_request_error_rate", "merchant_latency_p95_ms",
        "merchant_error_rate_5m", "provider_latency_p95_ms", "provider_timeout_rate_5m", "provider_confirmation_delay_rate_15m",
        "provider_metrics_missing", "telemetry_age_ms", "amount_paise", "hour_of_day");
    public static final String LABEL = "confirmation_delayed";
    private static final String HEADER = "initiated_at," + String.join(",", FEATURE_COLUMNS) + "," + LABEL + ",episode_ids";

    private CsvWriter() {}

    public static void write(Path file, List<Example> examples) throws IOException {
        try (var w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            w.write(HEADER); w.newLine();
            for (var e : examples) { w.write(row(e)); w.newLine(); }
        }
    }

    private static String row(Example e) {
        var f = e.features();
        return String.join(",", e.initiatedAt().toString(), num(f.clientRttP95Ms()), num(f.clientRequestErrorRate()), num(f.merchantLatencyP95Ms()),
            num(f.merchantErrorRate5m()), num(f.providerLatencyP95Ms()), num(f.providerTimeoutRate5m()), num(f.providerConfirmationDelayRate15m()),
            bit(f.providerMetricsMissing()), Long.toString(f.telemetryAgeMs()), Long.toString(f.amountPaise()), Integer.toString(f.hourOfDay()),
            bit(e.delayed()), e.activeEpisodes().stream().map(String::valueOf).collect(Collectors.joining(";")));
    }

    /** Locale-independent; null → empty cell. */
    private static String num(Double v) { return v == null ? "" : Double.toString(v); }
    private static String bit(boolean b) { return b ? "1" : "0"; }
}
