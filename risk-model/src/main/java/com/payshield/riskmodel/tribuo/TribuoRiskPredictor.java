package com.payshield.riskmodel.tribuo;

import com.oracle.labs.mlrg.olcut.util.Pair;
import com.payshield.riskmodel.FeatureEncoder;
import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.ReasonCode;
import com.payshield.riskmodel.RiskPrediction;
import com.payshield.riskmodel.RiskPredictor;
import com.payshield.riskmodel.Standardizer;
import com.payshield.riskmodel.artifact.ModelArtifacts;
import com.payshield.riskmodel.artifact.ModelLoadException;
import com.payshield.riskmodel.artifact.ModelManifest;
import com.payshield.riskmodel.calibration.PlattCalibrator;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.tribuo.Model;
import org.tribuo.classification.Label;
import org.tribuo.classification.LabelFactory;
import org.tribuo.impl.ArrayExample;

/**
 * Calibrated Tribuo logistic regression. Immutable after load, so prediction is thread-safe.
 * <p>
 * Explanation (spec §11): the local contribution of feature i is (w_DELAYED,i − w_ON_TIME,i) × z_i, relative to the
 * training mean (z = 0). Up to three features pushing risk up by more than {@value #REASON_MIN_CONTRIBUTION} logit
 * become plain-language reasons; this is a per-prediction explanation, not global feature importance.
 */
public final class TribuoRiskPredictor implements RiskPredictor {
    private static final String[] NAMES = FeatureEncoder.FEATURE_ORDER.toArray(String[]::new);
    private static final double REASON_MIN_CONTRIBUTION = 0.25;
    private static final Map<String, ReasonCode> FEATURE_REASON = Map.of(
        "client_rtt_p95_log", ReasonCode.CLIENT_CONNECTION_UNSTABLE, "client_request_error_rate", ReasonCode.CLIENT_CONNECTION_UNSTABLE,
        "merchant_latency_p95_log", ReasonCode.MERCHANT_RESPONSE_DEGRADED, "merchant_error_rate_5m", ReasonCode.MERCHANT_ERRORS_ELEVATED,
        "provider_latency_p95_log", ReasonCode.PROVIDER_RESPONSE_SLOW, "provider_timeout_rate_5m", ReasonCode.RECENT_PROVIDER_TIMEOUTS,
        "provider_confirmation_delay_rate_15m", ReasonCode.CONFIRMATION_DELAYS_ELEVATED, "provider_metrics_missing", ReasonCode.PROVIDER_METRICS_MISSING);

    private final Model<Label> model; private final ModelManifest manifest; private final Standardizer std;
    private final PlattCalibrator calibrator; private final double[] delta;

    private TribuoRiskPredictor(Model<Label> model, ModelManifest manifest) {
        this.model = model; this.manifest = manifest;
        this.std = new Standardizer(manifest.standardizerMeans(), manifest.standardizerStds());
        this.calibrator = new PlattCalibrator(manifest.plattA(), manifest.plattB());
        this.delta = deltaWeights(model, manifest.positiveLabel());
    }

    /** @throws ModelLoadException if the artifact is missing, tampered with or incompatible — callers fall back */
    public static TribuoRiskPredictor load(Path dir) throws ModelLoadException {
        var loaded = ModelArtifacts.load(dir);
        return new TribuoRiskPredictor(loaded.model(), loaded.manifest());
    }

    @Override public String version() { return manifest.modelVersion(); }

    @Override
    public RiskPrediction predict(PaymentFeatures f) {
        double[] z = std.apply(FeatureEncoder.encode(f, manifest.imputation()));
        double raw = model.predict(new ArrayExample<>(LabelFactory.UNKNOWN_LABEL, NAMES, z)).getOutputScores().get(manifest.positiveLabel()).getScore();
        double p = calibrator.apply(raw);
        var ranked = new ArrayList<Integer>();
        for (int i = 0; i < z.length; i++) if (delta[i] * z[i] > REASON_MIN_CONTRIBUTION && FEATURE_REASON.containsKey(NAMES[i])) ranked.add(i);
        ranked.sort((a, b) -> Double.compare(delta[b] * z[b], delta[a] * z[a]));
        var reasons = new LinkedHashSet<ReasonCode>();
        ranked.stream().limit(3).forEach(i -> reasons.add(FEATURE_REASON.get(NAMES[i])));
        if (f.providerMetricsMissing()) reasons.add(ReasonCode.PROVIDER_METRICS_MISSING);
        return new RiskPrediction((int) Math.round(p * 100), p, List.copyOf(reasons), manifest.modelVersion());
    }

    private static double[] deltaWeights(Model<Label> model, String positive) {
        Map<String, List<Pair<String, Double>>> top = model.getTopFeatures(-1);
        Map<String, Double> pos = toMap(top.get(positive));
        Map<String, Double> neg = top.entrySet().stream().filter(e -> !e.getKey().equals(positive) && !e.getKey().equals(Model.ALL_OUTPUTS))
            .findFirst().map(e -> toMap(e.getValue())).orElse(Map.of());
        double[] d = new double[NAMES.length];
        for (int i = 0; i < NAMES.length; i++) d[i] = pos.getOrDefault(NAMES[i], 0.0) - neg.getOrDefault(NAMES[i], 0.0);
        return d;
    }

    private static Map<String, Double> toMap(List<Pair<String, Double>> pairs) {
        var m = new HashMap<String, Double>();
        if (pairs != null) pairs.forEach(p -> m.put(p.getA(), p.getB()));
        return m;
    }
}
