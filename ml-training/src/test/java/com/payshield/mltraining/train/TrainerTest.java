package com.payshield.mltraining.train;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.mltraining.dataset.DatasetGenerator;
import com.payshield.mltraining.dataset.Splits;
import com.payshield.mltraining.dataset.Splitter;
import com.payshield.riskmodel.artifact.ModelArtifacts;
import com.payshield.riskmodel.tribuo.TribuoRiskPredictor;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrainerTest {
    static final DatasetGenerator.Config CFG = DatasetGenerator.Config.defaults(42).withHorizon(Duration.ofDays(6));
    static Splits splits;
    @TempDir Path out;

    @BeforeAll static void data() {
        splits = Splitter.split(new DatasetGenerator().generate(CFG), CFG.start(), Duration.ofDays(4), Duration.ofDays(1), Duration.ofHours(1));
    }

    @Test void beatsPrevalenceAndWritesAnArtifactTheServingPathScoresIdentically() throws Exception {
        var result = new Trainer().train(splits, "risk-lr-test", CFG);
        assertThat(result.test().prAuc()).isGreaterThan(result.test().prevalence() * 1.5);
        assertThat(result.test().brier()).isLessThan(result.test().prevalence() * (1 - result.test().prevalence()));   // beats a constant prediction

        ModelArtifacts.write(out, result.model(), result.manifest());
        assertThat(ModelArtifacts.readManifest(out).modelSha256()).hasSize(64);
        var serving = TribuoRiskPredictor.load(out);
        for (int i = 0; i < 50; i++)
            assertThat(serving.predict(splits.test().get(i).features()).probability()).isEqualTo(result.testScores()[i]);
    }

    /**
     * Structural-leakage canary: with the training labels shuffled nothing real is left to learn, so across shuffles the
     * test PR-AUC of the RAW model scores must average out at chance (= prevalence). Raw, because Platt calibration is
     * fitted on validation (true labels) and may pick a negative slope, legitimately flipping a noise direction the right
     * way round. One shuffle alone is not enough either: its noise weights can line up with a real feature by luck. A leak
     * through the train features would lift EVERY shuffle, so the mean would stay high.
     */
    @Test void shuffledLabelsDoNotBeatChanceOnAverage() {
        var real = new Trainer().train(splits, "risk-lr-real", CFG).test();
        double[] shuffled = java.util.stream.LongStream.rangeClosed(1, 8)
            .mapToDouble(seed -> rawPrAuc(new Trainer().train(Trainer.shuffleTrainLabels(splits, seed), "risk-lr-shuffled", CFG))).toArray();
        double mean = java.util.Arrays.stream(shuffled).average().orElseThrow();
        assertThat(mean).as("shuffled PR-AUCs %s vs prevalence %s", java.util.Arrays.toString(shuffled), real.prevalence())
            .isLessThan(real.prevalence() * 1.3);
        assertThat(java.util.Arrays.stream(shuffled).max().orElseThrow()).isLessThan(real.prAuc());
    }

    static double rawPrAuc(Trainer.Result r) { return Metrics.report(r.testRawScores(), r.testLabels(), 0.5).prAuc(); }
}
