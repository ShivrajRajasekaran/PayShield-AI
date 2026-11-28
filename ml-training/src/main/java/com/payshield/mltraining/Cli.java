package com.payshield.mltraining;

import com.payshield.mltraining.dataset.CsvWriter;
import com.payshield.mltraining.dataset.DatasetGenerator;
import com.payshield.mltraining.dataset.Example;
import com.payshield.mltraining.dataset.Splits;
import com.payshield.mltraining.dataset.Splitter;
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
    static final String USAGE = "usage: generate [--seed=42] [--days=14] [--out=ml-training/out]   (train | evaluate | benchmark: later tasks)";
    static final Duration PURGE = Duration.ofHours(1);
    private Cli() {}

    public static void main(String[] args) {
        int code = run(args, System.out);
        if (code != 0) System.exit(code);
    }

    static int run(String[] args, PrintStream out) {
        if (args.length == 0 || !args[0].equals("generate")) { out.println(USAGE); return 2; }
        Map<String, String> opts = new HashMap<>(Map.of("seed", "42", "days", "14", "out", "ml-training/out"));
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
        try { generate(seed, days, Path.of(opts.get("out")), out); return 0; }
        catch (IOException e) { out.println("could not write the dataset: " + e.getMessage()); return 1; }
    }

    /** Splits the horizon 9 : 2 : 3 (train : validation : test), i.e. days 1–9, 10–11, 12–14 for the default 14 days. */
    static void generate(long seed, int days, Path dir, PrintStream out) throws IOException {
        var cfg = DatasetGenerator.Config.defaults(seed).withHorizon(Duration.ofDays(days));
        var data = new DatasetGenerator().generate(cfg);
        Duration train = cfg.horizon().multipliedBy(9).dividedBy(14), validation = cfg.horizon().multipliedBy(2).dividedBy(14);
        Splits s = Splitter.split(data, cfg.start(), train, validation, PURGE);

        Files.createDirectories(dir);
        CsvWriter.write(dir.resolve("train.csv"), s.train());
        CsvWriter.write(dir.resolve("validation.csv"), s.validation());
        CsvWriter.write(dir.resolve("test.csv"), s.test());

        var splits = new LinkedHashMap<String, Object>();
        splits.put("train", summary(s.train())); splits.put("validation", summary(s.validation())); splits.put("test", summary(s.test()));
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("dataset", "payshield-synthetic-v1");
        manifest.put("seed", seed);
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

        out.printf("generated %d payments (seed %d, %d days) -> %s%n", data.size(), seed, days, dir.toAbsolutePath());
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
