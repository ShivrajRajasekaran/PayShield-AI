package com.payshield.mltraining.train;

import com.payshield.mltraining.dataset.DatasetGenerator;
import com.payshield.mltraining.dataset.Example;
import com.payshield.mltraining.dataset.Splits;
import com.payshield.riskmodel.FeatureEncoder;
import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.Standardizer;
import com.payshield.riskmodel.artifact.ModelManifest;
import com.payshield.riskmodel.calibration.PlattCalibrator;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import org.tribuo.Model;
import org.tribuo.MutableDataset;
import org.tribuo.classification.Label;
import org.tribuo.classification.LabelFactory;
import org.tribuo.classification.sgd.linear.LogisticRegressionTrainer;
import org.tribuo.impl.ArrayExample;
import org.tribuo.provenance.SimpleDataSourceProvenance;

/**
 * Fits imputation medians and the standardizer on TRAIN only, trains Tribuo logistic regression, Platt-calibrates on
 * VALIDATION, and reports on TEST at the HIGH cut-off. The test split is never used to choose anything.
 */
public final class Trainer {
    public static final String POSITIVE = "DELAYED", NEGATIVE = "ON_TIME";
    /** D3 HIGH band (index ≥ 30), chosen from the VALIDATION threshold table in docs/evaluation-results.md, never from test. */
    public static final double HIGH_CUTOFF = 0.30;
    static final String[] NAMES = FeatureEncoder.FEATURE_ORDER.toArray(String[]::new);

    /** @param testRawScores uncalibrated model scores on test (calibration is fitted on validation and may flip the ranking) */
    public record Result(Model<Label> model, ModelManifest manifest, Metrics.Report validation, Metrics.Report test,
                         double[] testScores, double[] testRawScores, boolean[] testLabels) {}

    public Result train(Splits s, String version, DatasetGenerator.Config cfg) {
        var imputation = medians(s.train());
        var encodedTrain = s.train().stream().map(e -> FeatureEncoder.encode(e.features(), imputation)).toList();
        var std = Standardizer.fit(encodedTrain);
        var factory = new LabelFactory();
        var ds = new MutableDataset<Label>(new SimpleDataSourceProvenance("payshield-sim-seed-" + cfg.seed(), factory), factory);
        for (int i = 0; i < s.train().size(); i++)
            ds.add(new ArrayExample<>(new Label(s.train().get(i).delayed() ? POSITIVE : NEGATIVE), NAMES, std.apply(encodedTrain.get(i))));
        Model<Label> model = new LogisticRegressionTrainer().train(ds);

        var cal = PlattCalibrator.fit(raw(model, s.validation(), imputation, std), labels(s.validation()));
        double[] valP = calibrated(model, s.validation(), imputation, std, cal), testRaw = raw(model, s.test(), imputation, std);
        double[] testP = Arrays.stream(testRaw).map(cal::apply).toArray();
        var val = Metrics.report(valP, labels(s.validation()), HIGH_CUTOFF);
        var test = Metrics.report(testP, labels(s.test()), HIGH_CUTOFF);

        var dataset = new LinkedHashMap<String, Object>();
        dataset.put("generator", "payshield-synthetic-v1"); dataset.put("seed", cfg.seed()); dataset.put("start", cfg.start().toString());
        dataset.put("horizonDays", cfg.horizon().toDays()); dataset.put("trainRows", s.train().size());
        dataset.put("validationRows", s.validation().size()); dataset.put("testRows", s.test().size());
        var manifest = new ModelManifest(version, Instant.now(), "4.3.2", FeatureEncoder.FEATURE_ORDER, imputation, std.means(), std.stds(),
            "platt", cal.a(), cal.b(), POSITIVE, (int) DatasetGenerator.DEADLINE.toSeconds(), dataset, Map.of("validation", val, "test", test), null);
        return new Result(model, manifest, val, test, testP, testRaw, labels(s.test()));
    }

    static FeatureEncoder.Imputation medians(List<Example> train) {
        var present = train.stream().map(Example::features).filter(f -> !f.providerMetricsMissing()).toList();
        return new FeatureEncoder.Imputation(median(present, PaymentFeatures::providerLatencyP95Ms), median(present, PaymentFeatures::providerTimeoutRate5m),
                                             median(present, PaymentFeatures::providerConfirmationDelayRate15m));
    }

    private static double median(List<PaymentFeatures> fs, Function<PaymentFeatures, Double> g) {
        double[] xs = fs.stream().mapToDouble(f -> g.apply(f)).sorted().toArray();
        return xs.length == 0 ? 0 : xs[xs.length / 2];
    }

    static double[] raw(Model<Label> m, List<Example> xs, FeatureEncoder.Imputation imp, Standardizer std) {
        return xs.stream().mapToDouble(e -> m.predict(new ArrayExample<>(LabelFactory.UNKNOWN_LABEL, NAMES, std.apply(FeatureEncoder.encode(e.features(), imp))))
            .getOutputScores().get(POSITIVE).getScore()).toArray();
    }

    static double[] calibrated(Model<Label> m, List<Example> xs, FeatureEncoder.Imputation imp, Standardizer std, PlattCalibrator cal) {
        return Arrays.stream(raw(m, xs, imp, std)).map(cal::apply).toArray();
    }

    public static boolean[] labels(List<Example> xs) {
        boolean[] y = new boolean[xs.size()];
        for (int i = 0; i < y.length; i++) y[i] = xs.get(i).delayed();
        return y;
    }

    public static Splits shuffleTrainLabels(Splits s, long seed) {
        var labels = new ArrayList<>(s.train().stream().map(Example::delayed).toList());
        Collections.shuffle(labels, new Random(seed));
        var shuffled = new ArrayList<Example>();
        for (int i = 0; i < s.train().size(); i++) {
            var e = s.train().get(i);
            shuffled.add(new Example(e.initiatedAt(), e.features(), labels.get(i), e.activeEpisodes(), e.degraded()));
        }
        return new Splits(shuffled, s.validation(), s.test(), s.droppedInPurge(), s.droppedSpanningEpisode());
    }
}
