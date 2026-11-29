package com.payshield.riskmodel.tribuo;

import com.payshield.riskmodel.FeatureEncoder;
import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.Standardizer;
import com.payshield.riskmodel.artifact.ModelArtifacts;
import com.payshield.riskmodel.artifact.ModelManifest;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.tribuo.MutableDataset;
import org.tribuo.classification.Label;
import org.tribuo.classification.LabelFactory;
import org.tribuo.classification.sgd.linear.LogisticRegressionTrainer;
import org.tribuo.impl.ArrayExample;
import org.tribuo.provenance.SimpleDataSourceProvenance;

/** A tiny real Tribuo LR in which ONLY merchant latency drives the label, so expected reasons are known exactly. */
final class TestArtifacts {
    static final FeatureEncoder.Imputation IMP = new FeatureEncoder.Imputation(250, 0.0, 0.0);
    private TestArtifacts() {}

    static void writeMerchantLatencyModel(Path dir) throws Exception {
        var rnd = new SplittableRandom(11);
        List<double[]> rows = new ArrayList<>(); List<Boolean> ys = new ArrayList<>();
        for (int i = 0; i < 4_000; i++) {
            double merchantMs = Math.exp(Math.log(120) + rnd.nextDouble() * Math.log(40));      // 120 ms … 4.8 s
            var f = new PaymentFeatures(60 + rnd.nextDouble() * 60, 0, merchantMs, 0, 200 + rnd.nextDouble() * 100, 0.0, 0.0,
                rnd.nextInt(5_000), 50_000, rnd.nextInt(24));
            rows.add(FeatureEncoder.encode(f, IMP));
            ys.add(rnd.nextDouble() < 1 / (1 + Math.exp(-(Math.log(merchantMs) - Math.log(900)) * 3)));
        }
        var std = Standardizer.fit(rows);
        var factory = new LabelFactory();
        var ds = new MutableDataset<Label>(new SimpleDataSourceProvenance("test", factory), factory);
        String[] names = FeatureEncoder.FEATURE_ORDER.toArray(String[]::new);
        for (int i = 0; i < rows.size(); i++) ds.add(new ArrayExample<>(new Label(ys.get(i) ? "DELAYED" : "ON_TIME"), names, std.apply(rows.get(i))));
        var model = new LogisticRegressionTrainer().train(ds);
        ModelArtifacts.write(dir, model, new ModelManifest("risk-lr-test", Instant.parse("2026-11-28T00:00:00Z"), "4.3.2", FeatureEncoder.FEATURE_ORDER,
            IMP, std.means(), std.stds(), "platt", 1.0, 0.0, "DELAYED", 60, Map.of("rows", rows.size()), Map.of(), null));
    }
}
