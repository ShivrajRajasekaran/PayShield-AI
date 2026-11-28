package com.payshield.mltraining;

import com.payshield.mltraining.dataset.CsvWriter;
import com.payshield.mltraining.dataset.DatasetGenerator;
import com.payshield.mltraining.dataset.Example;
import com.payshield.mltraining.dataset.Splits;
import com.payshield.mltraining.dataset.Splitter;
import com.payshield.mltraining.train.Trainer;
import com.payshield.riskmodel.artifact.ModelArtifacts;
import com.payshield.riskmodel.artifact.ModelLoadException;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

public final class Cli {
    static final String USAGE = """
        usage: generate [--seed=42] [--days=14] [--out=ml-training/out]
               train    [--seed=42] [--days=14] [--version=risk-lr-v1] [--out=app/src/main/resources/models/risk-lr-v1]
               evaluate [--seed=42] [--days=14] [--model=app/src/main/resources/models/risk-lr-v1] [--report=docs/evaluation-results.md]""";
    static final Duration PURGE = Duration.ofHours(1);
    private static final Map<String, Map<String, String>> DEFAULTS = Map.of(
        "generate", Map.of("seed", "42", "days", "14", "out", "ml-training/out"),
        "train", Map.of("seed", "42", "days", "14", "version", "risk-lr-v1", "out", "app/src/main/resources/models/risk-lr-v1"),
        "evaluate", Map.of("seed", "42", "days", "14", "model", "app/src/main/resources/models/risk-lr-v1", "report", "docs/evaluation-results.md"));
    private Cli() {}

    public static void main(String[] args) {
        java.util.logging.Logger.getLogger("org.tribuo").setLevel(java.util.logging.Level.WARNING);   // per-iteration SGD loss lines
        int code = run(args, System.out);
        if (code != 0) System.exit(code);
    }

    static int run(String[] args, PrintStream out) {
        if (args.length == 0 || !DEFAULTS.containsKey(args[0])) { out.println(USAGE); return 2; }
        Map<String, String> opts = new HashMap<>(DEFAULTS.get(args[0]));
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            int eq = a.indexOf('=');
            if (!a.startsWith("--") || eq < 0 || !opts.containsKey(a.substring(2, eq))) { out.println(USAGE); return 2; }
            opts.put(a.substring(2, eq), a.substring(eq + 1));
        }
        long seed; int days;
        try { seed = Long.parseLong(opts.get("seed")); days = Integer.parseInt(opts.get("days")); }
        catch (NumberFormatException e) { out.println(USAGE); return 2; }
        if (days < 1 || days > 90) { out.println("--days must be 1..90\n" + USAGE); return 2; }

        var cfg = DatasetGenerator.Config.defaults(seed).withHorizon(Duration.ofDays(days));
        try {
            switch (args[0]) {
                case "generate" -> generate(cfg, days, Path.of(opts.get("out")), out);
                case "train" -> {
                    var r = new Trainer().train(split(cfg), opts.get("version"), cfg);
                    ModelArtifacts.write(Path.of(opts.get("out")), r.model(), r.manifest());
                    out.println("wrote " + Path.of(opts.get("out")).toAbsolutePath());
                    out.println("validation " + r.validation());
                    out.println("test       " + r.test());
                }
                default -> {
                    Evaluation.write(Path.of(opts.get("report")), Evaluation.run(seed, days, Path.of(opts.get("model")), split(cfg)));
                    out.println("wrote " + Path.of(opts.get("report")).toAbsolutePath());
                }
            }
            return 0;
        } catch (IOException | ModelLoadException e) {
            out.println(args[0] + " failed: " + e.getMessage());
            return 1;
        }
    }

    /** Splits the horizon 9 : 2 : 3 (train : validation : test), i.e. days 1–9, 10–11, 12–14 for the default 14 days. */
    static Splits split(DatasetGenerator.Config cfg) {
        return split(new DatasetGenerator().generate(cfg), cfg);
    }
    private static Splits split(List<Example> data, DatasetGenerator.Config cfg) {
        return Splitter.split(data, cfg.start(), cfg.horizon().multipliedBy(9).dividedBy(14), cfg.horizon().multipliedBy(2).dividedBy(14), PURGE);
    }

    static void generate(DatasetGenerator.Config cfg, int days, Path dir, PrintStream out) throws IOException {
        var data = new DatasetGenerator().generate(cfg);
        Splits s = split(data, cfg);
        Duration train = cfg.horizon().multipliedBy(9).dividedBy(14), validation = cfg.horizon().multipliedBy(2).dividedBy(14);

        Files.createDirectories(dir);
        CsvWriter.write(dir.resolve("train.csv"), s.train());
        CsvWriter.write(dir.resolve("validation.csv"), s.validation());
        CsvWriter.write(dir.resolve("test.csv"), s.test());

        var splits = new LinkedHashMap<String, Object>();
        splits.put("train", summary(s.train())); splits.put("validation", summary(s.validation())); splits.put("test", summary(s.test()));
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("dataset", "payshield-synthetic-v1");
        manifest.put("seed", cfg.seed());
        manifest.put("start", cfg.start().toString());
        manifest.put("horizon", cfg.horizon().toString());
        manifest.put("validationStart", cfg.start().plus(train).toString());
        manifest.put("testStart", cfg.start().plus(train).plus(validation).toString());
        manifest.put("purge", PURGE.toString());
        manifest.put("labelDeadline", DatasetGenerator.DEADLINE.toString());
        manifest.put("label", CsvWriter.LABEL);
        manifest.put("featureColumns", CsvWriter.FEATURE_COLUMNS);
        manifest.put("groupingColumn", "episode_ids");
        manifest.put("generated", data.size());
        manifest.put("droppedInPurge", s.droppedInPurge());
        manifest.put("droppedSpanningEpisode", s.droppedSpanningEpisode());
        manifest.put("splits", splits);
        JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValue(dir.resolve("manifest.json").toFile(), manifest);

        out.printf("generated %d payments (seed %d, %d days) -> %s%n", data.size(), cfg.seed(), days, dir.toAbsolutePath());
        splits.forEach((name, sum) -> out.printf("  %-10s %s%n", name, sum));
        out.printf("  dropped    %d in purge gaps, %d spanning an earlier split's incident%n", s.droppedInPurge(), s.droppedSpanningEpisode());
    }

    private static Map<String, Object> summary(List<Example> xs) {
        long delayed = xs.stream().filter(Example::delayed).count();
        var m = new LinkedHashMap<String, Object>();
        m.put("rows", xs.size());
        m.put("delayed", delayed);
        m.put("prevalence", xs.isEmpty() ? 0.0 : Math.round(10_000.0 * delayed / xs.size()) / 10_000.0);
        m.put("from", xs.isEmpty() ? null : xs.getFirst().initiatedAt().toString());
        m.put("to", xs.isEmpty() ? null : xs.getLast().initiatedAt().toString());
        m.put("incidents", xs.stream().flatMap(e -> e.activeEpisodes().stream()).distinct().count());
        return m;
    }
}
