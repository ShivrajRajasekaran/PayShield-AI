package com.payshield.reconciliation;

import com.payshield.common.web.CorrelationIds;
import com.payshield.payment.PaymentVerificationService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Database-backed recovery loop (§15): open cases for due attempts → claim a leased batch (SKIP LOCKED, committed) →
 * for each claim, ask the provider with NO lock held → re-lock and persist with the lease check. A crash mid-batch loses
 * nothing: unfinished leases lapse and another run (or node) picks the cases up.
 */
@Component
public class ReconciliationJob {
    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);
    private final String owner = "recon-" + UUID.randomUUID();
    private final CaseOpener opener; private final CaseClaimer claimer; private final ReconciliationService service;
    private final PaymentVerificationService verification; private final IntentExpiryJob expiry; private final ReconciliationProperties props;
    private final MeterRegistry meters; private final Clock clock;

    ReconciliationJob(CaseOpener opener, CaseClaimer claimer, ReconciliationService service, PaymentVerificationService verification,
                      IntentExpiryJob expiry, ReconciliationProperties props, MeterRegistry meters, Clock clock) {
        this.opener = opener; this.claimer = claimer; this.service = service; this.verification = verification; this.expiry = expiry;
        this.props = props; this.meters = meters; this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${payshield.reconciliation.interval:5s}")
    void scheduled() {
        if (!props.enabled()) return;
        runOnce();
        expireIntents();
    }

    public void runOnce() {
        Timer.Sample run = Timer.start(meters);
        openDueCases();
        int checked = 0;
        for (var claim : claimer.claim(owner, clock.instant(), props.batchSize())) {   // row locks already released here
            try (var cid = CorrelationIds.open("recon")) {
                var outcome = claim.recheckRequested() ? verification.verifyRequested(claim.attemptId())   // HTTP, no DB lock held
                                                       : verification.verify(claim.attemptId());
                boolean kept = service.complete(claim.caseId(), owner, outcome);                          // re-lock + lease check
                meters.counter("payshield.reconciliation.checks", "outcome", kept ? outcome.name() : "LEASE_LOST").increment();
                checked++;
            } catch (RuntimeException e) {
                // exception class only: messages can quote row values. The lease lapses and the case is retried.
                log.warn("reconciliation check failed case={} error={}", claim.caseId(), e.getClass().getSimpleName());
                meters.counter("payshield.reconciliation.checks", "outcome", "ERROR").increment();
            }
        }
        run.stop(meters.timer("payshield.reconciliation.run"));
        if (checked > 0) log.info("reconciliation run checked={}", checked);
    }

    public void openDueCases() { opener.openDue(clock.instant()); }

    public void expireIntents() { expiry.expire(clock.instant()); }
}
