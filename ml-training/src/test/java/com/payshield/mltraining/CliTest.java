package com.payshield.mltraining;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class CliTest {
    @TempDir Path out;
    final ByteArrayOutputStream console = new ByteArrayOutputStream();

    int run(String... args) { return Cli.run(args, new PrintStream(console, true, StandardCharsets.UTF_8)); }

    @Test void generateWritesThreeSplitsAndAManifestThatAgreeWithEachOther() throws Exception {
        assertThat(run("generate", "--seed=42", "--days=2", "--out=" + out)).isZero();

        var manifest = JsonMapper.builder().build().readTree(out.resolve("manifest.json").toFile());
        assertThat(manifest.get("seed").asLong()).isEqualTo(42);
        assertThat(manifest.get("label").asString()).isEqualTo("confirmation_delayed");
        for (String split : List.of("train", "validation", "test")) {
            List<String> lines = Files.readAllLines(out.resolve(split + ".csv"));
            assertThat(lines.getFirst()).isEqualTo("initiated_at,client_rtt_p95_ms,client_request_error_rate,merchant_latency_p95_ms,merchant_error_rate_5m,"
                + "provider_latency_p95_ms,provider_timeout_rate_5m,provider_confirmation_delay_rate_15m,provider_metrics_missing,telemetry_age_ms,"
                + "amount_paise,hour_of_day,confirmation_delayed,episode_ids");
            assertThat(lines).hasSize(1 + manifest.get("splits").get(split).get("rows").asInt());
            assertThat(lines.subList(1, lines.size())).allSatisfy(l -> assertThat(l.split(",", -1)).hasSize(14));
        }
        assertThat(console.toString(StandardCharsets.UTF_8)).contains("train").contains("validation").contains("test");
    }

    @Test void trainWritesALoadableArtifactAndEvaluateReportsHeldOutMetricsFromIt() throws Exception {
        Path model = out.resolve("model"), report = out.resolve("eval.md");
        assertThat(run("train", "--seed=42", "--days=4", "--version=risk-lr-cli", "--out=" + model)).isZero();
        assertThat(com.payshield.riskmodel.tribuo.TribuoRiskPredictor.load(model).version()).isEqualTo("risk-lr-cli");

        assertThat(run("evaluate", "--seed=42", "--days=4", "--model=" + model, "--report=" + report)).isZero();
        assertThat(Files.readString(report)).contains("Synthetic simulator data: establishes prototype behaviour, not real-world UPI accuracy.")
            .contains("risk-lr-cli").contains("rules-v1").contains("PR-AUC").contains("Brier").contains("p95").contains("Validation threshold table");
    }

    /** Each generator owns one marked section: re-running one never disturbs (or duplicates) another. */
    @Test void benchmarkAndEvaluateShareOneReportWithoutClobberingEachOther() throws Exception {
        Path model = out.resolve("model"), report = out.resolve("eval.md");
        assertThat(run("train", "--seed=42", "--days=4", "--out=" + model)).isZero();
        assertThat(run("evaluate", "--seed=42", "--days=4", "--model=" + model, "--report=" + report)).isZero();
        assertThat(run("benchmark", "--seed=42", "--days=4", "--model=" + model, "--report=" + report)).isZero();
        String once = Files.readString(report);
        assertThat(once).contains("<!-- evaluation:start -->", "<!-- benchmark:start -->", "Risk model evaluation",
            "Deferred attempts are reported separately and are never counted as successful payments", "| A |", "| B |", "| C |", "| C= |");
        assertThat(run("benchmark", "--seed=42", "--days=4", "--model=" + model, "--report=" + report)).isZero();
        assertThat(Files.readString(report)).isEqualTo(once);                                      // deterministic and idempotent
        assertThat(run("evaluate", "--seed=42", "--days=4", "--model=" + model, "--report=" + report)).isZero();
        assertThat(Files.readString(report)).contains("<!-- benchmark:start -->").containsOnlyOnce("<!-- evaluation:start -->");
    }

    @Test void comparisonDRendersARunFileIntoItsOwnSection() throws Exception {
        Path input = out.resolve("d.json"), report = out.resolve("eval.md");
        Files.writeString(input, """
            {"generatedAt":"2026-11-28T10:00:00Z","repetitions":1,"windowSeconds":240,"simulatorSeed":42,"delayScale":1.0,
             "modes":{"on":{"duplicateCredits":0,"payments":[
                {"scenario":"CALLBACK_LOST","paise":50101,"expected":"COMPLETED","final":"COMPLETED","millis":64210,"credits":1,"reversals":0,"initiations":1,"providerCreates":1}]},
              "off":{"duplicateCredits":0,"payments":[
                {"scenario":"CALLBACK_LOST","paise":50101,"expected":"COMPLETED","final":"PENDING","millis":null,"credits":0,"reversals":0,"initiations":1,"providerCreates":1}]}}}""");
        assertThat(run("comparison-d", "--input=" + input, "--report=" + report)).isZero();
        assertThat(Files.readString(report)).contains("<!-- comparison-d:start -->", "CALLBACK_LOST", "1/1", "0/1");
    }

    @Test void benchmarkWithATamperedModelFailsLoudly() throws Exception {
        Path model = out.resolve("model");
        assertThat(run("train", "--seed=42", "--days=4", "--out=" + model)).isZero();
        Files.write(model.resolve("model.tribuo"), new byte[]{9}, java.nio.file.StandardOpenOption.APPEND);
        assertThat(run("benchmark", "--seed=42", "--days=4", "--model=" + model, "--report=" + out.resolve("x.md"))).isEqualTo(1);
    }

    @Test void evaluateWithATamperedModelFailsLoudly() throws Exception {
        Path model = out.resolve("model");
        assertThat(run("train", "--seed=42", "--days=4", "--out=" + model)).isZero();
        Files.write(model.resolve("model.tribuo"), new byte[]{9}, java.nio.file.StandardOpenOption.APPEND);
        assertThat(run("evaluate", "--seed=42", "--days=4", "--model=" + model, "--report=" + out.resolve("x.md"))).isEqualTo(1);
        assertThat(console.toString(StandardCharsets.UTF_8)).contains("checksum");
    }

    @Test void unknownCommandsAndBadOptionsPrintUsageAndFail() {
        assertThat(run("frobnicate")).isEqualTo(2);
        assertThat(run("generate", "--days=0")).isEqualTo(2);
        assertThat(run("generate", "--seed=abc")).isEqualTo(2);
        assertThat(console.toString(StandardCharsets.UTF_8)).contains("usage");
    }
}
