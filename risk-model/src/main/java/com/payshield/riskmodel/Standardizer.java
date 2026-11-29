package com.payshield.riskmodel;

import java.util.List;

/** Per-column z-score fitted on the training split only; a constant column keeps std 1 (no division by zero). */
public record Standardizer(double[] means, double[] stds) {
    public static Standardizer fit(List<double[]> rows) {
        int n = rows.size(), d = rows.getFirst().length;
        double[] mean = new double[d], std = new double[d];
        for (double[] r : rows) for (int j = 0; j < d; j++) mean[j] += r[j] / n;
        for (double[] r : rows) for (int j = 0; j < d; j++) std[j] += Math.pow(r[j] - mean[j], 2) / n;
        for (int j = 0; j < d; j++) std[j] = std[j] < 1e-12 ? 1.0 : Math.sqrt(std[j]);
        return new Standardizer(mean, std);
    }

    public double[] apply(double[] x) {
        double[] z = new double[x.length];
        for (int j = 0; j < x.length; j++) z[j] = (x[j] - means[j]) / stds[j];
        return z;
    }
}
