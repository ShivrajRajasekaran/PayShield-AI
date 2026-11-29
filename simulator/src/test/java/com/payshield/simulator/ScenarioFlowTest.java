package com.payshield.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * D4 magic amounts, as the merchant observes them (create reply, lookup, webhooks). Test timing: delay-scale 0.05, so the
 * 1–3 s callback is 50–150 ms, PENDING_LONG's 90 s is 4.5 s and the 20 s recovery delay is 1 s; timeout-sleep is 300 ms.
 */
class ScenarioFlowTest extends SimulatorTestBase {
    @Test void callbackLostSucceedsWithoutWebhook() {
        create("ps-lost-0001", 50_001);
        await().atMost(Duration.ofSeconds(2)).until(() -> "SUCCEEDED".equals(lookup("lost-0001").get("status")));
        sleep(Duration.ofMillis(500));
        assertThat(webhooks("lost-0001")).isEmpty();
    }

    @Test void duplicateSendsTheSameEventThreeTimes() {
        create("ps-dup-0001", 50_002);
        await().atMost(Duration.ofSeconds(3)).until(() -> webhooks("dup-0001").size() == 3);
        assertThat(webhooks("dup-0001")).extracting(e -> e.get("eventId")).containsOnly(webhooks("dup-0001").getFirst().get("eventId"));
        assertThat(deliveries("dup-0001")).allMatch(SimulatorTestBase::validSignature);
    }

    @Test void outOfOrderSendsSucceededThenAStalePending() {
        create("ps-ooo-0001", 50_003);
        await().atMost(Duration.ofSeconds(3)).until(() -> webhooks("ooo-0001").size() == 2);
        var events = webhooks("ooo-0001");
        assertThat(events).extracting(e -> e.get("type")).containsExactly("payment.succeeded", "payment.pending");
        assertThat(Instant.parse((String) events.get(1).get("occurredAt"))).isBefore(Instant.parse((String) events.get(0).get("occurredAt")));
        assertThat(lookup("ooo-0001")).containsEntry("status", "SUCCEEDED");     // the provider itself never regresses
    }

    @Test void pendingLongSendsPendingThenSucceededLate() {
        create("ps-plong-0001", 50_004);
        await().atMost(Duration.ofSeconds(2)).until(() -> webhooks("plong-0001").size() == 1);
        assertThat(lookup("plong-0001")).containsEntry("status", "PENDING");
        await().atMost(Duration.ofSeconds(8)).until(() -> webhooks("plong-0001").size() == 2);
        assertThat(webhooks("plong-0001")).extracting(e -> e.get("type")).containsExactly("payment.pending", "payment.succeeded");
    }

    @Test void timeoutAfterAcceptRepliesLateButRecordsThePaymentAndReplaysFast() {
        var start = Instant.now();
        assertThat(create("ps-taa-0001", 50_005).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(Duration.between(start, Instant.now())).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        assertThat(lookupStatus("taa-0001")).isEqualTo(HttpStatus.OK);
        var replayStart = Instant.now();
        assertThat(create("ps-taa-0001", 50_005).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(Duration.between(replayStart, Instant.now())).isLessThan(Duration.ofMillis(300));
    }

    /** decisions.md trip-wire: the app recovers by lookup → 404 → a re-send with the SAME key, which must be accepted. */
    @Test void timeoutBeforeAcceptStoresNothingThenAcceptsTheSameKeyResend() {
        var start = Instant.now();
        assertThat(create("ps-tba-0001", 50_006).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(Duration.between(start, Instant.now())).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        assertThat(lookupStatus("tba-0001")).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(create("ps-tba-0001", 50_006).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        await().atMost(Duration.ofSeconds(2)).until(() -> "SUCCEEDED".equals(lookup("tba-0001").get("status")));
    }

    @Test void finalFailure() {
        create("ps-ffail-0001", 50_007);
        await().atMost(Duration.ofSeconds(2)).until(() -> webhooks("ffail-0001").size() == 1);
        assertThat(webhooks("ffail-0001").getFirst().get("type")).isEqualTo("payment.failed");
        assertThat(lookup("ffail-0001")).containsEntry("status", "FAILED");
    }

    @Test void reversalFollowsSuccess() {
        create("ps-rev-0001", 50_008);
        await().atMost(Duration.ofSeconds(4)).until(() -> webhooks("rev-0001").size() == 2);
        assertThat(webhooks("rev-0001")).extracting(e -> e.get("type")).containsExactly("payment.succeeded", "payment.reversed");
        assertThat(lookup("rev-0001")).containsEntry("status", "SUCCEEDED").containsEntry("recovery", "REVERSED");
    }

    @Test void refundFollowsSuccess() {
        create("ps-ref-0001", 50_009);
        await().atMost(Duration.ofSeconds(4)).until(() -> webhooks("ref-0001").size() == 2);
        assertThat(webhooks("ref-0001").get(1).get("type")).isEqualTo("refund.completed");
        assertThat(lookup("ref-0001")).containsEntry("recovery", "REFUNDED");
    }

    /** decisions.md trip-wire: a different INTEGER amount, everywhere (reply, lookup, webhook), so quarantine is exercised. */
    @Test void amountMismatchReportsADifferentIntegerAmountEverywhere() {
        assertThat(create("ps-mis-0001", 50_010).getBody()).containsEntry("amountPaise", 50_110);
        assertThat(lookup("mis-0001")).containsEntry("amountPaise", 50_110);
        await().atMost(Duration.ofSeconds(2)).until(() -> webhooks("mis-0001").size() == 1);
        assertThat(((Map<?, ?>) webhooks("mis-0001").getFirst().get("data")).get("amountPaise")).isEqualTo(50_110);
    }

    @Test void badSignatureWebhookFailsVerificationButLookupIsTruthful() {
        create("ps-sig-0001", 50_011);
        await().atMost(Duration.ofSeconds(2)).until(() -> webhooks("sig-0001").size() == 1);
        assertThat(validSignature(deliveries("sig-0001").getFirst())).isFalse();
        assertThat(lookup("sig-0001")).containsEntry("status", "SUCCEEDED");
    }

    @Test void appSideHookAmountIsHealthyHere() {
        create("ps-wdb-0001", 50_012);
        await().atMost(Duration.ofSeconds(2)).until(() -> webhooks("wdb-0001").size() == 1);
        assertThat(webhooks("wdb-0001").getFirst().get("type")).isEqualTo("payment.succeeded");
        assertThat(validSignature(deliveries("wdb-0001").getFirst())).isTrue();
    }
}
