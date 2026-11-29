package com.payshield.riskmodel.tribuo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.ReasonCode;
import com.payshield.riskmodel.artifact.ModelArtifacts;
import com.payshield.riskmodel.artifact.ModelLoadException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TribuoRiskPredictorTest {
    @TempDir static Path dir;
    static TribuoRiskPredictor predictor;
    static final PaymentFeatures HEALTHY = new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13);
    static final PaymentFeatures SLOW_MERCHANT = new PaymentFeatures(80, 0, 4_000, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13);

    @BeforeAll static void load() throws Exception { TestArtifacts.writeMerchantLatencyModel(dir); predictor = TribuoRiskPredictor.load(dir); }

    @Test void degradedMerchantScoresHigherWithTheMatchingReasonOnly() {
        var healthy = predictor.predict(HEALTHY); var slow = predictor.predict(SLOW_MERCHANT);
        assertThat(slow.riskIndex()).isGreaterThan(healthy.riskIndex() + 30);
        assertThat(slow.reasons()).containsExactly(ReasonCode.MERCHANT_RESPONSE_DEGRADED);
        assertThat(healthy.reasons()).isEmpty();
        assertThat(slow.modelVersion()).isEqualTo("risk-lr-test");
        assertThat(slow.probability()).isBetween(0.0, 1.0);
        assertThat(slow.riskIndex()).isEqualTo((int) Math.round(slow.probability() * 100));
    }

    @Test void deterministicAndThreadSafe() throws Exception {
        var expected = predictor.predict(SLOW_MERCHANT);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = IntStream.range(0, 200).mapToObj(i -> pool.submit(() -> predictor.predict(SLOW_MERCHANT))).toList();
            for (var f : futures) assertThat(f.get()).isEqualTo(expected);
        }
    }

    @Test void missingProviderMetricsAreAlwaysReported() {
        var p = predictor.predict(new PaymentFeatures(80, 0, 120, 0.0, null, null, null, 2_000, 50_000, 13));
        assertThat(p.reasons()).contains(ReasonCode.PROVIDER_METRICS_MISSING);
    }

    @Test void aTamperedModelIsRefusedBeforeDeserialisation(@TempDir Path copy) throws Exception {
        TestArtifacts.writeMerchantLatencyModel(copy);
        Files.write(copy.resolve(ModelArtifacts.MODEL_FILE), new byte[]{1, 2, 3}, StandardOpenOption.APPEND);
        assertThatThrownBy(() -> TribuoRiskPredictor.load(copy)).isInstanceOf(ModelLoadException.class).hasMessageContaining("checksum");
    }

    @Test void aManifestForADifferentFeatureSchemaIsRefused(@TempDir Path copy) throws Exception {
        TestArtifacts.writeMerchantLatencyModel(copy);
        var manifest = copy.resolve(ModelArtifacts.MANIFEST_FILE);
        Files.writeString(manifest, Files.readString(manifest).replace("\"hour_cos\"", "\"hour_cosine\""));
        assertThatThrownBy(() -> TribuoRiskPredictor.load(copy)).isInstanceOf(ModelLoadException.class).hasMessageContaining("feature order");
    }

    @Test void aMissingArtifactIsALoadFailureNotACrash(@TempDir Path empty) {
        assertThatThrownBy(() -> TribuoRiskPredictor.load(empty)).isInstanceOf(ModelLoadException.class);
    }
}
