package com.payshield.reconciliation;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.payshield.payment.PaymentVerificationService.Outcome;
import com.payshield.support.Fixtures;
import com.payshield.support.IntegrationTestBase;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

class ReconciliationIT extends IntegrationTestBase {
    @Autowired ReconciliationJob job; @Autowired CaseClaimer claimer; @Autowired ReconciliationService service;
    @Autowired JdbcClient jdbc; @Autowired TransactionTemplate tx;
    Fixtures fx;

    /**
     * A week before wall-clock "now": attempts other ITs left in the shared database are not due yet, so every batch here
     * holds only this class's cases, whatever ran before it. Not -1 day: the risk ITs live there and count recently
     * initiated attempts, so this class's fixtures would leak into their provider-stat windows.
     */
    @BeforeEach void setUp() { fx = new Fixtures(jdbc); clock.advance(Duration.ofDays(-7)); }

    UUID dueAttempt(String providerStatus, String walletStatus) {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        var a = fx.attempt(i, w, 50_000, providerStatus, walletStatus);
        jdbc.sql("update payment_attempts set next_check_at = ?, initiated_at = ? where id = ?")
            .params(ts(clock.instant().minusSeconds(1)), ts(clock.instant().minusSeconds(61)), a).update();
        return a;
    }
    static Timestamp ts(Instant i) { return Timestamp.from(i); }
    String ref(UUID a) { return jdbc.sql("select provider_reference from payment_attempts where id = ?").param(a).query(String.class).single(); }
    void lookupReturns(UUID a, String status) {
        PROVIDER.stubFor(get("/sim/v1/payments/" + a).willReturn(okJson("""
            {"providerReference":"%s","merchantReference":"%s","amountPaise":50000,"currency":"INR","status":"%s","recovery":"NONE"}""".formatted(ref(a), a, status))));
    }
    String caseColumn(UUID a, String column) {
        return jdbc.sql("select " + column + "::text from reconciliation_cases where attempt_id = ? order by created_at desc limit 1")
            .param(a).query((rs, i) -> rs.getString(1)).list().getFirst();          // may be NULL
    }
    Instant nextCheck(UUID a) {
        return jdbc.sql("select next_check_at from reconciliation_cases where attempt_id = ?").param(a).query(Timestamp.class).single().toInstant();
    }
    String attemptColumn(UUID a, String column) {
        return jdbc.sql("select " + column + "::text from payment_attempts where id = ?").param(a).query((rs, i) -> rs.getString(1)).single();
    }
    int lookups(UUID a) { return PROVIDER.findAll(getRequestedFor(urlEqualTo("/sim/v1/payments/" + a))).size(); }
    int audits(UUID entity, String action) {
        return jdbc.sql("select count(*) from audit_events where entity_id = ? and action = ?").params(entity, action).query(Integer.class).single();
    }
    UUID caseId(UUID a) { return UUID.fromString(caseColumn(a, "id")); }

    // --------------------------------------------------------------------------------------------- recovery

    @Test void aLostCallbackIsRecoveredByPollingAndCreditedOnce() {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        lookupReturns(a, "SUCCEEDED");
        job.runOnce();
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
        assertThat(caseColumn(a, "status")).isEqualTo("RESOLVED");
        assertThat(caseColumn(a, "reason")).isEqualTo("CONFIRMATION_OVERDUE");
        assertThat(audits(caseId(a), "CASE_OPENED")).isEqualTo(1);
        assertThat(audits(caseId(a), "CASE_RESOLVED")).isEqualTo(1);
        job.runOnce();
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
        assertThat(lookups(a)).isEqualTo(1);
    }

    @Test void aCreditExceptionIsRetriedWithoutAskingTheProvider() {
        var a = dueAttempt("SUCCEEDED", "CREDIT_EXCEPTION");
        job.runOnce();
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
        assertThat(caseColumn(a, "reason")).isEqualTo("CREDIT_PENDING");
        assertThat(lookups(a)).isZero();
    }

    @Test void anAttemptSettledMeanwhileClosesItsCaseWithoutAProviderCall() {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        job.openDueCases();
        jdbc.sql("update payment_attempts set provider_status = 'FAILED' where id = ?").param(a).update();   // e.g. a webhook
        job.runOnce();
        assertThat(caseColumn(a, "status")).isEqualTo("RESOLVED");
        assertThat(lookups(a)).isZero();
    }

    @Test void atMostOneOpenCasePerAttempt() {
        var a = dueAttempt("UNKNOWN", "NOT_CREDITED");
        job.openDueCases(); job.openDueCases();
        assertThat(jdbc.sql("select count(*) from reconciliation_cases where attempt_id = ?").param(a).query(Integer.class).single()).isEqualTo(1);
        assertThat(caseColumn(a, "reason")).isEqualTo("INITIATION_UNKNOWN");
    }

    // ------------------------------------------------------------------------------------ leases and locks

    @Test void concurrentWorkersClaimDisjointBatches() throws Exception {
        for (int i = 0; i < 20; i++) dueAttempt("PENDING", "NOT_CREDITED");
        job.openDueCases();
        var start = new CountDownLatch(1);
        Future<List<CaseClaimer.Claim>> a, b;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            a = pool.submit(() -> { start.await(); return claimer.claim("worker-a", clock.instant(), 20); });
            b = pool.submit(() -> { start.await(); return claimer.claim("worker-b", clock.instant(), 20); });
            start.countDown();
        }
        var ids = new HashSet<UUID>();
        a.get().forEach(c -> assertThat(ids.add(c.caseId())).isTrue());
        b.get().forEach(c -> assertThat(ids.add(c.caseId())).as("claimed twice").isTrue());
        assertThat(ids).hasSizeGreaterThanOrEqualTo(20);
    }

    @Test void anExpiredLeaseIsReclaimedAndTheStaleOwnerCannotComplete() {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        job.openDueCases();
        var claimA = claimer.claim("worker-a", clock.instant(), 50).stream().filter(c -> c.attemptId().equals(a)).findFirst().orElseThrow();
        assertThat(claimer.claim("worker-b", clock.instant(), 50)).noneMatch(c -> c.caseId().equals(claimA.caseId()));
        clock.advance(Duration.ofSeconds(31));                                     // worker-a "crashed"
        assertThat(claimer.claim("worker-b", clock.instant(), 50)).anyMatch(c -> c.caseId().equals(claimA.caseId()));
        assertThat(service.complete(claimA.caseId(), "worker-a", Outcome.NO_CHANGE)).isFalse();
        assertThat(caseColumn(a, "retry_count")).isEqualTo("0");                    // the stale result changed nothing
    }

    /** §15: claim in a short transaction, release, THEN call the provider; another transaction can lock both rows meanwhile. */
    @Test void noRowLockIsHeldDuringTheProviderCall() throws Exception {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        PROVIDER.stubFor(get("/sim/v1/payments/" + a).willReturn(okJson("""
            {"providerReference":"%s","merchantReference":"%s","amountPaise":50000,"currency":"INR","status":"PENDING","recovery":"NONE"}""".formatted(ref(a), a))
            .withFixedDelay(1_500)));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var running = pool.submit(job::runOnce);
            Thread.sleep(700);                                                        // the job is inside the HTTP call
            assertThat(lookups(a)).isEqualTo(1);
            assertThatCode(() -> tx.executeWithoutResult(s -> {
                jdbc.sql("set local lock_timeout = '200ms'").update();
                jdbc.sql("select id from payment_attempts where id = ? for update").param(a).query(UUID.class).single();
                jdbc.sql("select id from reconciliation_cases where attempt_id = ? for update").param(a).query(UUID.class).list();
            })).doesNotThrowAnyException();
            running.get();
        }
    }

    // ------------------------------------------------------------------ §17 "worker restarts during reconciliation"

    @Autowired CaseOpener opener; @Autowired IntentExpiryJob expiry; @Autowired com.payshield.payment.PaymentVerificationService verification;
    @Autowired ReconciliationProperties props; @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    /** A fresh job instance has a new owner id: exactly what a restarted process (or a second node) looks like. */
    ReconciliationJob restartedWorker() { return new ReconciliationJob(opener, claimer, service, verification, expiry, props, meters, clock); }

    /**
     * Render Free suspends an idle app: no worker runs while it sleeps, but time (and the provider) move on. The FIRST run of
     * the woken process (the scheduler fires it right after startup) settles everything that was in flight from verified
     * provider answers, exactly once, and later runs (or a second process) change nothing.
     */
    @Test void afterAnHourAsleepTheFirstRunOfTheWokenProcessSettlesWhatWasInFlightExactlyOnce() {
        var lostCallback = dueAttempt("PENDING", "NOT_CREDITED");     // success webhook never arrived before the app slept
        var unknownStart = dueAttempt("UNKNOWN", "NOT_CREDITED");     // initiation outcome unknown when it slept
        var creditFailed = dueAttempt("SUCCEEDED", "CREDIT_EXCEPTION");
        lookupReturns(lostCallback, "SUCCEEDED");
        lookupReturns(unknownStart, "FAILED");
        clock.advance(Duration.ofHours(1));                            // asleep: nothing ran, longer than the 30 min SLA

        var woken = restartedWorker();
        woken.runOnce();
        assertThat(fx.entries(lostCallback, "CREDIT")).isEqualTo(1);
        assertThat(attemptColumn(unknownStart, "provider_status")).isEqualTo("FAILED");
        assertThat(fx.entries(unknownStart, "CREDIT")).isZero();      // never credited without the provider's word
        assertThat(fx.entries(creditFailed, "CREDIT")).isEqualTo(1);   // verified earlier: credited without a provider call
        assertThat(lookups(creditFailed)).isZero();
        for (var a : List.of(lostCallback, unknownStart, creditFailed)) assertThat(caseColumn(a, "status")).isEqualTo("RESOLVED");

        woken.runOnce(); restartedWorker().runOnce();
        assertThat(fx.entries(lostCallback, "CREDIT")).isEqualTo(1);
        assertThat(fx.entries(creditFailed, "CREDIT")).isEqualTo(1);
        assertThat(lookups(lostCallback)).isEqualTo(1);                // resolved cases are not asked about again
    }

    /** The worker died after leasing the case but before asking the provider: the durable case waits out the lease, then recovers. */
    @Test void aWorkerThatDiesAfterClaimingIsReplacedOnceItsLeaseExpires() {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        lookupReturns(a, "SUCCEEDED");
        job.openDueCases();
        var dead = claimer.claim("worker-dead", clock.instant(), 50).stream().filter(c -> c.attemptId().equals(a)).findFirst().orElseThrow();

        var restarted = restartedWorker();
        restarted.runOnce();                                                       // lease still held: hands off
        assertThat(lookups(a)).isZero();
        assertThat(caseColumn(a, "lease_owner")).isEqualTo("worker-dead");

        clock.advance(Duration.ofSeconds(31));                                     // lease (30 s) lapsed
        restarted.runOnce();
        assertThat(lookups(a)).isEqualTo(1);
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
        assertThat(caseColumn(a, "status")).isEqualTo("RESOLVED");
        assertThat(caseColumn(a, "lease_owner")).isNull();
        assertThat(service.complete(dead.caseId(), "worker-dead", Outcome.UPDATED)).as("the dead worker's late result").isFalse();
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
    }

    /**
     * The worker died after the money moved but before recording completion: the replacement finds the attempt already
     * credited, closes the case without a provider call and without crediting again.
     */
    @Test void aWorkerThatDiesAfterCreditingButBeforeCompletingNeverCausesASecondCredit() {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        lookupReturns(a, "SUCCEEDED");
        job.openDueCases();
        claimer.claim("worker-dead", clock.instant(), 50);
        verification.verify(a);                                                     // its HTTP call and the credit happened...
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);                           // ...then the process died (no complete)
        assertThat(caseColumn(a, "status")).isEqualTo("OPEN");

        clock.advance(Duration.ofSeconds(31));
        restartedWorker().runOnce();
        assertThat(caseColumn(a, "status")).isEqualTo("RESOLVED");
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(UUID.fromString(attemptColumn(a, "wallet_id")))).isEqualTo(50_000);
        assertThat(lookups(a)).isEqualTo(1);                                        // only the dead worker's
    }

    // ---------------------------------------------------------------------------------- backoff and SLA

    @Test void anUnavailableProviderBacksOffExponentiallyUpToTheCap() {
        var a = dueAttempt("UNKNOWN", "NOT_CREDITED");
        PROVIDER.stubFor(get("/sim/v1/payments/" + a).willReturn(serverError()));
        job.runOnce();
        assertThat(Duration.between(clock.instant(), nextCheck(a))).isEqualTo(Duration.ofSeconds(10));
        assertThat(caseColumn(a, "last_error")).isEqualTo("PROVIDER_UNAVAILABLE");
        clock.advance(Duration.ofSeconds(10));
        job.runOnce();
        assertThat(Duration.between(clock.instant(), nextCheck(a))).isEqualTo(Duration.ofSeconds(20));
        jdbc.sql("update reconciliation_cases set retry_count = 12, next_check_at = ? where attempt_id = ?").params(ts(clock.instant()), a).update();
        job.runOnce();
        assertThat(Duration.between(clock.instant(), nextCheck(a))).isEqualTo(Duration.ofMinutes(5));
    }

    /**
     * The SLA escalates the CASE for a person, but it is not contradicted evidence: the attempt is not frozen, so when the
     * provider finally confirms the payment it is credited and the case closes on its own.
     */
    @Test void anSlaBreachEscalatesTheCaseButALateVerifiedSuccessStillCredits() {
        var a = dueAttempt("UNKNOWN", "NOT_CREDITED");
        PROVIDER.stubFor(get("/sim/v1/payments/" + a).willReturn(serverError()));
        job.runOnce();
        clock.advance(Duration.ofMinutes(31));
        job.runOnce();
        assertThat(caseColumn(a, "status")).isEqualTo("ESCALATED");
        assertThat(attemptColumn(a, "recovery_status")).isNotEqualTo("ESCALATED");
        assertThat(audits(caseId(a), "CASE_ESCALATED")).isEqualTo(1);
        job.runOnce(); clock.advance(Duration.ofMinutes(6)); job.runOnce();          // still unavailable: escalated once only
        assertThat(audits(caseId(a), "CASE_ESCALATED")).isEqualTo(1);

        lookupReturns(a, "SUCCEEDED");
        clock.advance(Duration.ofMinutes(6));
        job.runOnce();
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
        assertThat(caseColumn(a, "status")).isEqualTo("RESOLVED");
    }

    @Test void aContradictedAttemptOpensAnEscalatedCaseThatIsNeverPolledOrAutoResolved() {
        var a = dueAttempt("SUCCEEDED", "NOT_CREDITED");
        jdbc.sql("update payment_attempts set recovery_status = 'ESCALATED' where id = ?").param(a).update();
        job.runOnce();
        assertThat(caseColumn(a, "status")).isEqualTo("ESCALATED");
        assertThat(caseColumn(a, "reason")).isEqualTo("PROVIDER_DATA_CONFLICT");
        clock.advance(Duration.ofMinutes(10)); job.runOnce();
        assertThat(lookups(a)).isZero();
        assertThat(fx.entries(a, "CREDIT")).isZero();
        assertThat(caseColumn(a, "status")).isEqualTo("ESCALATED");
    }

    // --------------------------------------------------------------------------------------- admin actions

    @Test void anAdminRecheckOfADisputedAttemptRefreshesEvidenceOnceAndNeverCredits() {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        jdbc.sql("update payment_attempts set recovery_status = 'ESCALATED' where id = ?").param(a).update();
        job.openDueCases();
        UUID admin = fx.customer("ADMIN");
        lookupReturns(a, "SUCCEEDED");
        service.adminRecheck(caseId(a), admin);
        assertThat(caseColumn(a, "recheck_requested_by")).isEqualTo("admin:" + admin);
        job.runOnce();
        assertThat(lookups(a)).isEqualTo(1);
        assertThat(attemptColumn(a, "provider_status")).isEqualTo("SUCCEEDED");        // fresh evidence recorded
        assertThat(fx.entries(a, "CREDIT")).isZero();                                     // escalation is still a hard stop
        assertThat(caseColumn(a, "recheck_requested_by")).isNull();
        clock.advance(Duration.ofMinutes(10)); job.runOnce();
        assertThat(lookups(a)).isEqualTo(1);                                              // once per request, not a poll
        assertThat(jdbc.sql("select actor from audit_events where entity_id = ? and action = 'ADMIN_RECHECK_QUEUED'").param(caseId(a))
            .query(String.class).single()).isEqualTo("admin:" + admin);
    }

    @Test void anAdminEscalationMarksCaseAndAttemptWithABoundedNote() {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        job.openDueCases();
        service.adminEscalate(caseId(a), fx.customer("ADMIN"), "customer called ".repeat(30));
        assertThat(caseColumn(a, "status")).isEqualTo("ESCALATED");
        assertThat(attemptColumn(a, "recovery_status")).isEqualTo("ESCALATED");
        assertThat(jdbc.sql("select length(details_json->>'note') from audit_events where entity_id = ? and action = 'ADMIN_ESCALATED'")
            .param(caseId(a)).query(Integer.class).single()).isLessThanOrEqualTo(200);
    }

    // ------------------------------------------------------------------------------------------- expiry

    @Test void anUnpaidIntentExpiresAfterItsTtlButOneWithALiveAttemptDoesNot() {
        clock.reset();
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0);
        var unpaid = fx.intent(c, w, 50_000, "OPEN");
        var paying = fx.intent(c, w, 60_000, "OPEN"); fx.attempt(paying, w, 60_000, "PENDING", "NOT_CREDITED");
        clock.advance(Duration.ofMinutes(16));
        job.expireIntents();
        assertThat(jdbc.sql("select status from topup_intents where id = ?").param(unpaid).query(String.class).single()).isEqualTo("EXPIRED");
        assertThat(jdbc.sql("select status from topup_intents where id = ?").param(paying).query(String.class).single()).isEqualTo("OPEN");
    }
}
