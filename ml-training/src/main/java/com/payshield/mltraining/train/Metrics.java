package com.payshield.mltraining.train;

import java.util.Arrays;

public final class Metrics {
    /**
     * @param precision NaN when nothing was warned (never a flattering 1.0)
     * @param prAuc     average precision (step-wise PR-AUC); compare against {@code prevalence}, its chance level
     * @param brier     mean squared error of the probabilities; a constant prevalence guess scores prevalence × (1 − prevalence)
     */
    public record Report(int n, double prevalence, double threshold, double precision, double recall, double prAuc, double brier,
                         long warned, long missedIncidents, long falseWarnings) {}

    private Metrics() {}

    public static Report report(double[] p, boolean[] y, double threshold) {
        int n = p.length; long pos = 0, tp = 0, fp = 0, fn = 0; double brier = 0;
        for (int i = 0; i < n; i++) {
            if (y[i]) pos++;
            boolean warn = p[i] >= threshold;
            if (warn && y[i]) tp++; else if (warn) fp++; else if (y[i]) fn++;
            brier += Math.pow(p[i] - (y[i] ? 1 : 0), 2);
        }
        double precision = tp + fp == 0 ? Double.NaN : tp / (double) (tp + fp);
        double recall = pos == 0 ? Double.NaN : tp / (double) pos;
        return new Report(n, pos / (double) n, threshold, precision, recall, averagePrecision(p, y), brier / n, tp + fp, fn, fp);
    }

    static double averagePrecision(double[] p, boolean[] y) {
        Integer[] idx = new Integer[p.length];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> Double.compare(p[b], p[a]));
        long pos = 0;
        for (boolean v : y) if (v) pos++;
        if (pos == 0) return Double.NaN;
        double ap = 0; long tp = 0;
        for (int k = 0; k < idx.length; k++) if (y[idx[k]]) { tp++; ap += tp / (double) (k + 1); }
        return ap / pos;
    }

    /** Nearest-rank percentile, q in (0, 1]. */
    public static long percentile(long[] xs, double q) {
        long[] s = xs.clone();
        Arrays.sort(s);
        return s[(int) Math.ceil(q * s.length) - 1];
    }
}
