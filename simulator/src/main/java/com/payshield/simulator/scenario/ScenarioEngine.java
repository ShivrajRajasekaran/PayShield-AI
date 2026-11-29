package com.payshield.simulator.scenario;

import static com.payshield.simulator.ledger.SimPayment.Status.FAILED;
import static com.payshield.simulator.ledger.SimPayment.Status.SUCCEEDED;

import com.payshield.simulator.chaos.ChaosConfig;
import com.payshield.simulator.chaos.OutcomeModel;
import com.payshield.simulator.chaos.runtime.ConditionsSource;
import com.payshield.simulator.config.SimProperties;
import com.payshield.simulator.ledger.SimPayment;
import com.payshield.simulator.ledger.SimPaymentStore;
import com.payshield.simulator.webhook.WebhookDispatcher;
import com.payshield.simulator.webhook.WebhookEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Drives a payment's lifecycle per {@link Scenario} (D4 magic amounts).
 * <ul>
 *   <li><b>Determinism:</b> every random draw for a payment comes from a generator derived from (seed, merchantReference),
 *       so a payment behaves the same whatever else arrived before it.</li>
 *   <li><b>Delivery order:</b> one payment's webhooks go out strictly one after another — each delivery, including its
 *       retries, finishes before the next starts — so a SUCCEEDED still retrying can never land after a later REVERSED.
 *       Out-of-order arrival happens only where a scenario sends it on purpose (CALLBACK_OUT_OF_ORDER).</li>
 * </ul>
 */
@Component
public class ScenarioEngine implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ScenarioEngine.class);
    private static final String WRONG_SECRET = "whsec_wrong_secret_for_the_bad_signature_case";
    private final SimPaymentStore store; private final WebhookDispatcher webhooks; private final SimProperties props; private final Clock clock;
    private final ConditionsSource conditions;
    private final OutcomeModel outcomes = new OutcomeModel(ChaosConfig.defaults());
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("sim-timer").daemon().factory());
    // delivery sleeps between retries, so it runs off the timer thread
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, CompletableFuture<Void>> deliveryChains = new ConcurrentHashMap<>();
    private final Set<String> timedOutKeys = ConcurrentHashMap.newKeySet();

    ScenarioEngine(SimPaymentStore store, WebhookDispatcher webhooks, SimProperties props, Clock clock, ConditionsSource conditions) {
        this.store = store; this.webhooks = webhooks; this.props = props; this.clock = clock; this.conditions = conditions;
    }

    /**
     * Called once, after a NEW payment is stored (never on an idempotent replay).
     *
     * @return true when the create reply must be held past the merchant's read timeout (accepted, but answered too late)
     */
    public boolean onCreated(SimPayment p) {
        String ref = p.merchantReference(), secret = props.webhookSecret();
        var rnd = randomFor(ref);
        Duration d = callbackDelay(rnd);
        // switch EXPRESSION on purpose: it is exhaustiveness-checked, so a new Scenario constant fails the build until it is
        // wired here (a switch statement would compile and silently do nothing, indistinguishable from CALLBACK_LOST)
        return switch (p.scenario()) {
            case HEALTHY -> conditions.live() ? underChaos(ref, rnd) : healthy(d, ref);
            case TIMEOUT_BEFORE_ACCEPT, AMOUNT_MISMATCH -> healthy(d, ref);
            case TIMEOUT_AFTER_ACCEPT -> { after(d, ref, () -> settle(ref, SUCCEEDED, secret)); yield true; }
            case CALLBACK_LOST -> { after(d, ref, () -> store.update(ref, x -> x.withStatus(SUCCEEDED))); yield false; }
            case CALLBACK_DUPLICATE -> {
                after(d, ref, () -> store.update(ref, x -> x.withStatus(SUCCEEDED))
                    .ifPresent(x -> deliver(ref, () -> sendCopies(event(x, "payment.succeeded", clock.instant()), 3))));
                yield false;
            }
            case CALLBACK_OUT_OF_ORDER -> {
                after(d, ref, () -> {
                    var pending = store.find(ref).orElseThrow();
                    var staleAt = clock.instant().minusSeconds(1);                // the stale event OCCURRED before the success
                    settle(ref, SUCCEEDED, secret);
                    notify(ref, event(pending, "payment.pending", staleAt), secret);
                });
                yield false;
            }
            case PENDING_LONG -> {
                after(d, ref, () -> {
                    store.find(ref).ifPresent(x -> notify(ref, event(x, "payment.pending", clock.instant()), secret));
                    after(props.scaled(props.longPending()), ref, () -> settle(ref, SUCCEEDED, secret));
                });
                yield false;
            }
            case FINAL_FAILURE -> { after(d, ref, () -> settle(ref, FAILED, secret)); yield false; }
            case SUCCESS_THEN_REVERSAL -> { settleThenRecover(d, ref, SimPayment.Recovery.REVERSED, "payment.reversed"); yield false; }
            case REFUND_AFTER_SUCCESS -> { settleThenRecover(d, ref, SimPayment.Recovery.REFUNDED, "refund.completed"); yield false; }
            case BAD_SIGNATURE -> { after(d, ref, () -> settle(ref, SUCCEEDED, WRONG_SECRET)); yield false; }
        };
    }

    private boolean healthy(Duration d, String ref) { after(d, ref, () -> settle(ref, SUCCEEDED, props.webhookSecret())); return false; }

    /**
     * Chaos profile, no magic amount: the outcome is sampled from the conditions at initiation. Never confirmed → stays
     * PENDING; a lost callback settles silently (only a lookup finds it); a provider timeout answers the create late.
     */
    private boolean underChaos(String ref, SplittableRandom rnd) {
        var o = outcomes.sample(conditions.at(clock.instant()), rnd);
        if (o.confirmationDelay() != null)
            after(props.scaled(o.confirmationDelay()), ref, o.callbackLost()
                ? () -> store.update(ref, x -> x.withStatus(SUCCEEDED))
                : () -> settle(ref, SUCCEEDED, props.webhookSecret()));
        return o.providerTimedOut();
    }

    /** TIMEOUT_BEFORE_ACCEPT fires once per idempotency key: the merchant's same-key re-send must then be accepted. */
    public boolean firstTimeoutFor(String idempotencyKey) { return timedOutKeys.add(idempotencyKey); }

    /** Holds the current request thread (virtual) for sim.timeout-sleep, unscaled. */
    public void holdReply() {
        try { Thread.sleep(props.timeoutSleep()); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void settleThenRecover(Duration d, String ref, SimPayment.Recovery recovery, String type) {
        after(d, ref, () -> {
            settle(ref, SUCCEEDED, props.webhookSecret());
            after(props.scaled(props.recoveryDelay()), ref, () -> store.update(ref, x -> x.withRecovery(recovery))
                .ifPresent(x -> notify(ref, event(x, type, clock.instant()), props.webhookSecret())));
        });
    }

    private void settle(String ref, SimPayment.Status status, String secret) {
        store.update(ref, x -> x.withStatus(status))
            .ifPresent(x -> notify(ref, event(x, "payment." + status.name().toLowerCase(Locale.ROOT), clock.instant()), secret));
    }

    private void notify(String ref, WebhookEvent event, String secret) { deliver(ref, () -> webhooks.send(event, secret)); }

    private void sendCopies(WebhookEvent event, int copies) {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < copies; i++) pool.execute(withContext(MDC.getCopyOfContextMap(), () -> webhooks.send(event, props.webhookSecret())));
        }
    }

    /** Appends to this payment's delivery chain (see the class comment); the chain entry is dropped once it drains. */
    private void deliver(String ref, Runnable delivery) {
        var next = deliveryChains.compute(ref, (k, prev) ->
            (prev == null ? CompletableFuture.<Void>completedFuture(null) : prev).thenRunAsync(withContext(MDC.getCopyOfContextMap(), logged(ref, delivery)), workers));
        next.whenComplete((v, e) -> deliveryChains.remove(ref, next));
    }

    static WebhookEvent event(SimPayment p, String type, Instant occurredAt) {
        return new WebhookEvent("evt_" + UUID.randomUUID().toString().replace("-", ""), type, occurredAt,
            new WebhookEvent.Data(p.providerReference(), p.merchantReference(), p.amountPaise(), p.currency(), p.status().name(), p.recovery().name()));
    }

    /** Stable across JVMs: String.hashCode is specified, and the golden-ratio multiplier spreads it over 64 bits. */
    SplittableRandom randomFor(String merchantRef) { return new SplittableRandom(props.seed() ^ (0x9E3779B97F4A7C15L * merchantRef.hashCode())); }

    Duration callbackDelay(String merchantRef) { return callbackDelay(randomFor(merchantRef)); }

    /** Uniform in [min, max], then scaled by sim.delay-scale. */
    private Duration callbackDelay(SplittableRandom rnd) {
        long min = props.callbackDelayMin().toMillis(), max = props.callbackDelayMax().toMillis();
        return props.scaled(Duration.ofMillis(min + rnd.nextLong(max - min + 1)));
    }

    /** Executors swallow (timer) or print to stderr (virtual threads) what a task throws, so every hop logs via SLF4J instead. */
    void after(Duration delay, String merchantRef, Runnable task) {
        var context = MDC.getCopyOfContextMap();                   // the creating request's correlation id
        try {
            timer.schedule(() -> {
                try { workers.execute(withContext(context, logged(merchantRef, task))); }
                catch (RejectedExecutionException e) { rejected(merchantRef); }
            }, delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            rejected(merchantRef);
        }
    }

    /**
     * Runs {@code task} with the MDC captured where it was scheduled, so a payment's later webhooks carry (and log) the
     * correlation id of the request that created it.
     */
    private static Runnable withContext(Map<String, String> context, Runnable task) {
        return () -> {
            var previous = MDC.getCopyOfContextMap();
            if (context == null) MDC.clear(); else MDC.setContextMap(context);
            try { task.run(); }
            finally { if (previous == null) MDC.clear(); else MDC.setContextMap(previous); }
        };
    }

    private static Runnable logged(String merchantRef, Runnable task) {
        return () -> {
            try { task.run(); }
            catch (RuntimeException e) { log.error("scheduled task failed merchantRef={}", merchantRef, e); }
        };
    }

    private static void rejected(String merchantRef) { log.warn("scheduled task rejected (engine closed) merchantRef={}", merchantRef); }

    @Override public void close() { timer.shutdownNow(); workers.shutdownNow(); }
}
