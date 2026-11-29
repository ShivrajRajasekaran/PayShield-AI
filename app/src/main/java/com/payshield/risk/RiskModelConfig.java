package com.payshield.risk;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.RiskPredictor;
import com.payshield.riskmodel.artifact.ModelArtifacts;
import com.payshield.riskmodel.artifact.ModelLoadException;
import com.payshield.riskmodel.tribuo.TribuoRiskPredictor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;

@Configuration(proxyBeanMethods = false)
class RiskModelConfig {
    private static final Logger log = LoggerFactory.getLogger(RiskModelConfig.class);

    /** Copies the classpath artifact to a temp dir (Tribuo reads files), verifies it, loads it. Any failure → rules fallback. */
    @Bean(destroyMethod = "close")
    BudgetedRiskPredictor riskPredictor(ResourceLoader resources, RiskProperties props) {
        return new BudgetedRiskPredictor(load(resources, props.modelLocation()), props.inferenceBudget());
    }

    @Bean RiskPolicy riskPolicy(RiskProperties props) { return new RiskPolicy(props); }

    static Optional<RiskPredictor> load(ResourceLoader resources, String location) {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("payshield-model");
            for (String name : new String[]{ModelArtifacts.MODEL_FILE, ModelArtifacts.MANIFEST_FILE})
                try (var in = resources.getResource(location + name).getInputStream()) { Files.copy(in, dir.resolve(name)); }
            var model = TribuoRiskPredictor.load(dir);
            warmUp(model);
            log.info("risk model loaded version={}", model.version());
            return Optional.of(model);
        } catch (IOException | ModelLoadException e) {
            log.warn("risk model unavailable, serving the rules-v1 fallback: {}", e.getMessage());
            return Optional.empty();
        } finally {
            deleteQuietly(dir);
        }
    }

    /**
     * Found on the 0.1 CPU deployment image: the FIRST prediction after a cold start paid for class initialisation and JIT
     * and overran the 250 ms budget, so the first visitor after every wake-up got the rules fallback. A few hundred
     * predictions at startup (well under a second there) compile the scoring path first. Never fatal.
     */
    static void warmUp(RiskPredictor model) {
        var neutral = new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 10_000, 12);
        try { for (int i = 0; i < WARM_UP_PREDICTIONS; i++) model.predict(neutral); }
        catch (RuntimeException e) { log.warn("risk model warm-up failed cause={}", e.getClass().getSimpleName()); }
    }
    static final int WARM_UP_PREDICTIONS = 300;

    private static void deleteQuietly(Path dir) {
        if (dir == null) return;
        try (var files = Files.list(dir)) {
            for (var f : files.toList()) Files.deleteIfExists(f);
            Files.deleteIfExists(dir);
        } catch (IOException e) {
            log.debug("could not delete model temp dir cause={}", e.getClass().getSimpleName());
        }
    }
}
