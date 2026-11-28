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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** Drives a payment's lifecycle per {@link Scenario}. Week 1: HEALTHY only (PENDING, then SUCCEEDED + webhook after 1-3 s). */
@Component
public class ScenarioEngine implements AutoCloseable {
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
        switch (p.scenario()) {
            case HEALTHY -> after(callbackDelay(), () -> settle(p.merchantReference(), SimPayment.Status.SUCCEEDED));
        }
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

    void after(Duration delay, Runnable task) { timer.schedule(() -> workers.execute(task), delay.toMillis(), TimeUnit.MILLISECONDS); }

    @Override public void close() { timer.shutdownNow(); workers.shutdownNow(); }
}
