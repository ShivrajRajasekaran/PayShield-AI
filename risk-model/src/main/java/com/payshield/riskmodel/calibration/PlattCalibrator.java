package com.payshield.riskmodel.calibration;

/** Platt scaling on logit(raw score), fitted by Newton–Raphson with Platt's target smoothing. */
public record PlattCalibrator(double a, double b) {
    public double apply(double raw) { return sigmoid(a * logit(raw) + b); }

    /** Fit on a held-out split (never the training rows), else the calibration is optimistic. */
    public static PlattCalibrator fit(double[] raw, boolean[] y) {
        int n = raw.length; long pos = 0;
        for (boolean v : y) if (v) pos++;
        double hi = (pos + 1.0) / (pos + 2.0), lo = 1.0 / (n - pos + 2.0);
        double a = 1, b = 0;
        for (int iter = 0; iter < 100; iter++) {
            double g1 = 0, g2 = 0, h11 = 1e-9, h22 = 1e-9, h12 = 0;
            for (int i = 0; i < n; i++) {
                double x = logit(raw[i]), p = sigmoid(a * x + b), t = y[i] ? hi : lo, d = p - t, w = p * (1 - p);
                g1 += d * x; g2 += d; h11 += w * x * x; h22 += w; h12 += w * x;
            }
            double det = h11 * h22 - h12 * h12;
            double da = (h22 * g1 - h12 * g2) / det, db = (h11 * g2 - h12 * g1) / det;
            a -= da; b -= db;
            if (Math.abs(da) < 1e-10 && Math.abs(db) < 1e-10) break;
        }
        return new PlattCalibrator(a, b);
    }

    static double logit(double p) { double q = Math.min(1 - 1e-7, Math.max(1e-7, p)); return Math.log(q / (1 - q)); }
    static double sigmoid(double z) { return 1 / (1 + Math.exp(-z)); }
}
