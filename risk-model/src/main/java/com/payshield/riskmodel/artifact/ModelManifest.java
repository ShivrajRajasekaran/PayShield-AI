package com.payshield.riskmodel.artifact;

import com.payshield.riskmodel.FeatureEncoder;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Frozen with the model: feature order, preprocessing, calibration, provenance, metrics and the model file's SHA-256. */
public record ModelManifest(String modelVersion, Instant createdAt, String tribuoVersion, List<String> featureOrder,
                            FeatureEncoder.Imputation imputation, double[] standardizerMeans, double[] standardizerStds,
                            String calibration, double plattA, double plattB, String positiveLabel, int labelDeadlineSeconds,
                            Map<String, Object> dataset, Map<String, Object> metrics, String modelSha256) {
    ModelManifest withHash(String sha256) {
        return new ModelManifest(modelVersion, createdAt, tribuoVersion, featureOrder, imputation, standardizerMeans, standardizerStds,
            calibration, plattA, plattB, positiveLabel, labelDeadlineSeconds, dataset, metrics, sha256);
    }
}
