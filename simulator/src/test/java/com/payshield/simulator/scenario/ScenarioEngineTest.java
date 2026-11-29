package com.payshield.simulator.scenario;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.payshield.simulator.chaos.Conditions;
import com.payshield.simulator.config.SimProperties;
import com.payshield.simulator.ledger.SimPayment;
import com.payshield.simulator.ledger.SimPaymentStore;
import com.payshield.simulator.webhook.WebhookDispatcher;
import com.payshield.simulator.webhook.WebhookEvent;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class ScenarioEngineTest {
    static final String SECRET = "s".repeat(32);
    final SimPaymentStore store = mock(SimPaymentStore.class);
    final WebhookDispatcher webhooks = mock(WebhookDispatcher.class);
    final ScenarioEngine engine = engine(7);

    ScenarioEngine engine(long seed) {
        return new ScenarioEngine(store, webhooks, new SimProperties("k".repeat(32), null, URI.create("http://localhost/h"), SECRET, seed, 0.001,
            null, null, null, null, null, null), Clock.systemUTC(), t -> Conditions.HEALTHY);
    }

    @AfterEach void close() { engine.close(); }

    static SimPayment payment(String ref, Scenario scenario) {
        return new SimPayment("SIM-" + ref, ref, "ps-" + ref, "h", 100, "INR", scenario, SimPayment.Status.PENDING, SimPayment.Recovery.NONE, Instant.EPOCH);
    }
    static SimPayment payment(String ref) { return payment(ref, Scenario.HEALTHY); }

    @Test void aFailingSettlementIsLoggedAndDoesNotStopLaterOnes(CapturedOutput output) {
        doThrow(new IllegalStateException("boom")).when(store).update(eq("ref-boom-0001"), any());
        doReturn(Optional.of(payment("ref-ok-000001").withStatus(SimPayment.Status.SUCCEEDED))).when(store).update(eq("ref-ok-000001"), any());

        engine.onCreated(payment("ref-boom-0001"));
        await().atMost(Duration.ofSeconds(2)).until(() -> output.getAll().contains("scheduled task failed merchantRef=ref-boom-0001"));
        assertThat(output.getAll()).contains("ERROR").contains("IllegalStateException: boom");

        engine.onCreated(payment("ref-ok-000001"));
        verify(webhooks, timeout(2000)).send(any(WebhookEvent.class), eq(SECRET));
    }

    @Test void workSubmittedAfterCloseIsLoggedNotThrown(CapturedOutput output) {
        engine.close();
        engine.onCreated(payment("ref-late-0001"));
        assertThat(output.getAll()).contains("rejected").contains("merchantRef=ref-late-0001");
    }

    /** decisions.md trip-wire: a payment's draws depend on (seed, merchantReference) only, never on arrival order. */
    @Test void randomnessIsPerPaymentNotPerArrivalOrder() {
        try (var other = engine(7); var reseeded = engine(8)) {
            IntStream.range(0, 50).forEach(i -> other.callbackDelay("ref-noise-" + i));
            var refs = IntStream.range(0, 20).mapToObj(i -> "ref-det-" + i).toList();
            assertThat(refs.stream().map(other::callbackDelay).toList()).isEqualTo(refs.stream().map(engine::callbackDelay).toList());
            assertThat(refs.stream().map(reseeded::callbackDelay).toList()).isNotEqualTo(refs.stream().map(engine::callbackDelay).toList());
        }
    }

    /**
     * decisions.md trip-wire (delivery-order policy): one payment's webhooks go out strictly one after another, so a
     * SUCCEEDED delivery still retrying can never arrive after the later REVERSED event.
     */
    @Test void aPaymentsWebhooksAreDeliveredInOrderEvenWhenOneIsSlow() {
        var p = payment("ref-order-0001", Scenario.SUCCESS_THEN_REVERSAL);
        when(store.update(eq(p.merchantReference()), any())).thenAnswer(inv -> Optional.of(inv.<UnaryOperator<SimPayment>>getArgument(1).apply(p)));
        List<String> log = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            String type = inv.<WebhookEvent>getArgument(0).type();
            log.add("start " + type);
            if (type.equals("payment.succeeded")) Thread.sleep(300);      // e.g. retrying a 5xx; the reversal is due after 20 ms
            log.add("end " + type);
            return null;
        }).when(webhooks).send(any(), any());

        engine.onCreated(p);

        await().atMost(Duration.ofSeconds(3)).until(() -> log.size() == 4);
        assertThat(log).containsExactly("start payment.succeeded", "end payment.succeeded", "start payment.reversed", "end payment.reversed");
    }
}
