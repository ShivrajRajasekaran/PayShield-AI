package com.payshield.risk;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.RiskPrediction;
import com.payshield.riskmodel.RiskPredictor;
import com.payshield.riskmodel.RuleBasedRiskPredictor;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The model within the D3 inference budget, else the transparent rule baseline — always labelled with the version that
 * actually answered. No model (load failed), a timeout or a crash never yields a fabricated score.
 */
public final class BudgetedRiskPredictor implements RiskPredictor, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(BudgetedRiskPredictor.class);
    private final Optional<RiskPredictor> model; private final Duration budget;
    private final RuleBasedRiskPredictor rules = new RuleBasedRiskPredictor();
    private final ExecutorService inference = Executors.newVirtualThreadPerTaskExecutor();

    public BudgetedRiskPredictor(Optional<RiskPredictor> model, Duration budget) { this.model = model; this.budget = budget; }

    public boolean modelLoaded() { return model.isPresent(); }

    @Override public String version() { return model.map(RiskPredictor::version).orElse(RuleBasedRiskPredictor.VERSION); }

    @Override
    public RiskPrediction predict(PaymentFeatures f) {
        if (model.isEmpty()) return rules.predict(f);
        var future = CompletableFuture.supplyAsync(() -> model.get().predict(f), inference);
        try {
            return future.get(budget.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException e) {
            future.cancel(true);
            log.warn("model inference fallback to {} cause={}", RuleBasedRiskPredictor.VERSION, e.getClass().getSimpleName());
            return rules.predict(f);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return rules.predict(f);
        }
    }

    @Override public void close() { inference.shutdownNow(); }
}
