package com.payshield.simulator.scenario;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.payshield.simulator.config.SimProperties;
import com.payshield.simulator.ledger.SimPayment;
import com.payshield.simulator.ledger.SimPaymentStore;
import com.payshield.simulator.webhook.WebhookDispatcher;
import com.payshield.simulator.webhook.WebhookEvent;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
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
    final ScenarioEngine engine = new ScenarioEngine(store, webhooks,
        new SimProperties("k".repeat(32), null, URI.create("http://localhost/h"), SECRET, 7, 0.001, null, null), Clock.systemUTC());

    @AfterEach void close() { engine.close(); }

    static SimPayment payment(String ref) {
        return new SimPayment("SIM-" + ref, ref, "ps-" + ref, "h", 100, "INR", Scenario.HEALTHY, SimPayment.Status.PENDING, SimPayment.Recovery.NONE, Instant.EPOCH);
    }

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
}
