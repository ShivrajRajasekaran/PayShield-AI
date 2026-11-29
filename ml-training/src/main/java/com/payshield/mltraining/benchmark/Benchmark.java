package com.payshield.mltraining.benchmark;

import com.payshield.mltraining.train.Metrics;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/**
 * §18 comparisons A/B/C on ONE fault schedule: every arm replays the same held-out attempts, so the warning policy is the
 * only difference. A warning is the app's HIGH band (index ≥ high-from), the one that needs an acknowledgement and can
 * make a customer defer. Whether a warned customer defers is a seeded draw per ATTEMPT, never the label, and the draw is
 * shared by all arms (common random numbers), so arms differ only where their warnings differ.
 * <p>Accounting, kept separate on purpose: a deferred attempt is never a success; "completed on time" counts only
 * completions; a missed incident is an incident nobody warned about. Deferred customers may retry later; that is not
 * modelled, so deferred is reported, not counted as completed.
 */
public final class Benchmark {
    /** Per-attempt labels (incident = no verified confirmation within the deadline) and both predictors' outputs. */
    public record Scored(boolean[] incident, int[] rulesIndex, double[] modelProbability) {
        public Scored {
            if (incident.length != rulesIndex.length || incident.length != modelProbability.length) throw new IllegalArgumentException("length mismatch");
        }
        int n() { return incident.length; }
    }

    /**
     * @param cutoff   the warning threshold on the 0..100 index, or -1 for "never warn"
     * @param brier    calibrated-probability error; NaN unless the arm's score IS a calibrated probability (C, C=)
     */
    public record Row(String arm, String policy, int cutoff, double deferralRate, int n, int incidents, int warned, int warnedIncidents,
                      int falseWarnings, int deferred, int deferredIncidents, int deferredNonIncidents, int completed, int completedOnTime,
                      int completedDelayed, int missedIncidents, double precision, double recall, double prAuc, double brier) {}

    public record Result(List<Row> rows, int highFrom, int equalRecallCutoff, double rulesValidationRecall, double modelValidationRecall) {}

    static final double[] DEFERRAL_RATES = {1.0, 0.5};
    private Benchmark() {}

    public static Result compare(Scored test, Scored validation, int highFrom, long seed) {
        double rulesValRecall = recall(validation.incident(), warn(validation.rulesIndex(), highFrom));
        int eq = equalRecallCutoff(validation, rulesValRecall);
        double modelValRecall = recall(validation.incident(), warn(modelIndex(validation), eq));

        double[] draw = draws(test.n(), seed);
        var rows = new ArrayList<Row>();
        for (double rate : DEFERRAL_RATES) {
            rows.add(row("A", "no pre-payment warning", -1, rate, test, new boolean[test.n()], draw, null, false));
            rows.add(row("B", "rules-v1 warning", highFrom, rate, test, warn(test.rulesIndex(), highFrom), draw, asScores(test.rulesIndex()), false));
            rows.add(row("C", "ML warning, production band", highFrom, rate, test, warn(modelIndex(test), highFrom), draw, test.modelProbability(), true));
            rows.add(row("C=", "ML warning, equal recall to B (cut-off chosen on validation)", eq, rate, test, warn(modelIndex(test), eq), draw,
                          test.modelProbability(), true));
        }
        return new Result(List.copyOf(rows), highFrom, eq, rulesValRecall, modelValRecall);
    }

    /** The largest model cut-off whose VALIDATION recall still reaches the rules' validation recall (test data never consulted). */
    static int equalRecallCutoff(Scored validation, double targetRecall) {
        int[] idx = modelIndex(validation);
        for (int c = 100; c >= 0; c--) if (recall(validation.incident(), warn(idx, c)) >= targetRecall) return c;
        return 0;
    }

    private static Row row(String arm, String policy, int cutoff, double rate, Scored s, boolean[] warned, double[] draw,
                           double[] scores, boolean calibrated) {
        int n = s.n(), incidents = 0, w = 0, wInc = 0, def = 0, defInc = 0, onTime = 0, delayed = 0, missed = 0;
        for (int i = 0; i < n; i++) {
            boolean y = s.incident()[i];
            if (y) incidents++;
            if (warned[i]) { w++; if (y) wInc++; }
            else if (y) missed++;
            if (warned[i] && draw[i] < rate) { def++; if (y) defInc++; continue; }     // deferred: neither success nor incident
            if (y) delayed++; else onTime++;
        }
        var metrics = scores == null ? null : Metrics.report(scores, s.incident(), cutoff / 100.0);
        return new Row(arm, policy, cutoff, rate, n, incidents, w, wInc, w - wInc, def, defInc, def - defInc, n - def, onTime, delayed, missed,
                       w == 0 ? Double.NaN : wInc / (double) w, incidents == 0 ? Double.NaN : wInc / (double) incidents,
                       metrics == null ? Double.NaN : metrics.prAuc(), calibrated ? metrics.brier() : Double.NaN);
    }

    /** One uniform draw per attempt position, seeded: "would this customer defer if warned". Independent of every label and score. */
    private static double[] draws(int n, long seed) {
        var rnd = new SplittableRandom(seed ^ 0x5DEECE66DL);
        double[] d = new double[n];
        for (int i = 0; i < n; i++) d[i] = rnd.nextDouble();
        return d;
    }

    /** Same mapping as TribuoRiskPredictor: index = round(probability × 100). */
    private static int[] modelIndex(Scored s) {
        int[] out = new int[s.n()];
        for (int i = 0; i < out.length; i++) out[i] = (int) Math.round(s.modelProbability()[i] * 100);
        return out;
    }
    private static boolean[] warn(int[] index, int cutoff) {
        boolean[] w = new boolean[index.length];
        for (int i = 0; i < w.length; i++) w[i] = index[i] >= cutoff;
        return w;
    }
    private static double recall(boolean[] y, boolean[] warned) {
        int pos = 0, tp = 0;
        for (int i = 0; i < y.length; i++) if (y[i]) { pos++; if (warned[i]) tp++; }
        return pos == 0 ? Double.NaN : tp / (double) pos;
    }
    private static double[] asScores(int[] index) {
        double[] p = new double[index.length];
        for (int i = 0; i < p.length; i++) p[i] = index[i] / 100.0;
        return p;
    }
}
