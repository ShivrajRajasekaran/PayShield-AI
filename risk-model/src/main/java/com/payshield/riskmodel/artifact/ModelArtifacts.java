package com.payshield.riskmodel.artifact;

import com.payshield.riskmodel.FeatureEncoder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.tribuo.Model;
import org.tribuo.classification.Label;
import tools.jackson.databind.json.JsonMapper;

/** Artifact layout: {@code <dir>/model.tribuo} (Tribuo protobuf) + {@code <dir>/manifest.json}. */
public final class ModelArtifacts {
    public static final String MODEL_FILE = "model.tribuo", MANIFEST_FILE = "manifest.json";
    public static final String SUPPORTED_TRIBUO = "4.3.";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private ModelArtifacts() {}

    public record Loaded(Model<Label> model, ModelManifest manifest) {}

    /** Writes the model, then the manifest stamped with the model file's SHA-256 (any hash passed in is replaced). */
    public static void write(Path dir, Model<Label> model, ModelManifest manifest) throws IOException {
        Files.createDirectories(dir);
        Path modelFile = dir.resolve(MODEL_FILE);
        model.serializeToFile(modelFile);
        Files.writeString(dir.resolve(MANIFEST_FILE), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(manifest.withHash(sha256(modelFile))) + "\n");
    }

    public static ModelManifest readManifest(Path dir) throws IOException {
        return JSON.readValue(Files.readString(dir.resolve(MANIFEST_FILE)), ModelManifest.class);
    }

    /** Verifies integrity and schema compatibility BEFORE deserialising anything (trusted-artifact rule). */
    public static Loaded load(Path dir) throws ModelLoadException {
        try {
            var manifest = readManifest(dir);
            if (manifest.modelSha256() == null || !sha256(dir.resolve(MODEL_FILE)).equals(manifest.modelSha256()))
                throw new ModelLoadException("model checksum mismatch", null);
            if (!FeatureEncoder.FEATURE_ORDER.equals(manifest.featureOrder())) throw new ModelLoadException("feature order mismatch", null);
            if (manifest.tribuoVersion() == null || !manifest.tribuoVersion().startsWith(SUPPORTED_TRIBUO))
                throw new ModelLoadException("unsupported tribuo version " + manifest.tribuoVersion(), null);
            if (manifest.standardizerMeans().length != FeatureEncoder.FEATURE_ORDER.size() || manifest.standardizerStds().length != FeatureEncoder.FEATURE_ORDER.size())
                throw new ModelLoadException("standardizer size mismatch", null);
            Model<Label> model = Model.deserializeFromFile(dir.resolve(MODEL_FILE)).castModel(Label.class);
            if (model.getOutputIDInfo().getID(new Label(manifest.positiveLabel())) < 0)
                throw new ModelLoadException("positive label " + manifest.positiveLabel() + " not in model", null);
            return new Loaded(model, manifest);
        } catch (ModelLoadException e) {
            throw e;
        } catch (Exception e) {                                  // IO, JSON, protobuf: never echo file contents
            throw new ModelLoadException("model load failed: " + e.getClass().getSimpleName(), e);
        }
    }

    static String sha256(Path p) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
