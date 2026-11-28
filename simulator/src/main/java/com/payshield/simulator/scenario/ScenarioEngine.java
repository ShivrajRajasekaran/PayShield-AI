package com.payshield.simulator.scenario;

import com.payshield.simulator.config.SimProperties;
import com.payshield.simulator.ledger.SimPayment;
import com.payshield.simulator.ledger.SimPaymentStore;
import com.payshield.simulator.webhook.WebhookDispatcher;
import com.payshield.simulator.webhook.WebhookEvent;
import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Drives a payment's lifecycle per {@link Scenario}. Week 1: HEALTHY only (PENDING, then SUCCEEDED + webhook after 1-3 s). */
@Component
public class ScenarioEngine implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ScenarioEngine.class);
    private final SimPaymentStore store; private final WebhookDispatcher webhooks; private final SimProperties props; private final Clock clock;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("sim-timer").daemon().factory());
    // delivery sleeps between retries, so it runs off the timer thread
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final SplittableRandom random;

    ScenarioEngine(SimPaymentStore store, WebhookDispatcher webhooks, SimProperties props, Clock clock) {
        this.store = store; this.webhooks = webhooks; this.props = props; this.clock = clock; this.random = new SplittableRandom(props.seed());
    }

    /** Called once, after a NEW payment is stored (never on an idempotent replay). */
    public void onCreated(SimPayment p) {
        // switch EXPRESSION on purpose: it is exhaustiveness-checked, so a new Scenario constant fails the build until it is
        // wired here (a switch statement would compile and silently do nothing, indistinguishable from CALLBACK_LOST)
        Runnable plan = switch (p.scenario()) {
            case HEALTHY -> () -> settle(p.merchantReference(), SimPayment.Status.SUCCEEDED);
        };
        after(callbackDelay(), p.merchantReference(), plan);
    }

    void settle(String merchantRef, SimPayment.Status status) {
        store.update(merchantRef, p -> p.withStatus(status))
            .ifPresent(p -> webhooks.send(event(p, "payment." + status.name().toLowerCase(Locale.ROOT)), props.webhookSecret()));
    }

    WebhookEvent event(SimPayment p, String type) {
        return new WebhookEvent("evt_" + UUID.randomUUID().toString().replace("-", ""), type, clock.instant(),
            new WebhookEvent.Data(p.providerReference(), p.merchantReference(), p.amountPaise(), p.currency(), p.status().name(), p.recovery().name()));
    }

    /** Uniform in [min, max], drawn from the seeded generator, then scaled by sim.delay-scale. */
    Duration callbackDelay() {
        long min = props.callbackDelayMin().toMillis(), max = props.callbackDelayMax().toMillis();
        return props.scaled(Duration.ofMillis(min + nextLong(max - min + 1)));
    }
    private synchronized long nextLong(long bound) { return random.nextLong(bound); }

    /** Executors swallow (timer) or print to stderr (virtual threads) what a task throws, so every hop logs via SLF4J instead. */
    void after(Duration delay, String merchantRef, Runnable task) {
        Runnable logged = () -> {
            try { task.run(); }
            catch (RuntimeException e) { log.error("scheduled task failed merchantRef={}", merchantRef, e); }
        };
        try {
            timer.schedule(() -> {
                try { workers.execute(logged); }
                catch (RejectedExecutionException e) { rejected(merchantRef); }
            }, delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            rejected(merchantRef);
        }
    }

    private static void rejected(String merchantRef) { log.warn("scheduled task rejected (engine closed) merchantRef={}", merchantRef); }

    @Override public void close() { timer.shutdownNow(); workers.shutdownNow(); }
}
