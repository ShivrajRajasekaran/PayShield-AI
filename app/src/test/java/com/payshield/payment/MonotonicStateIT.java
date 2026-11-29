package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.payment.provider.ProviderPaymentSnapshot;
import com.payshield.payment.provider.RecoveryEvidence;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.support.Fixtures;
import com.payshield.support.IntegrationTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * §10 regression matrix, independent of HTTP: the same {@link PaymentSettlement} serves webhooks and lookups, so whatever
 * order evidence arrives in, provider/wallet/recovery only move forward and the wallet is credited at most once.
 */
class MonotonicStateIT extends IntegrationTestBase {
    @Autowired PaymentSettlement settlement; @Autowired JdbcClient jdbc;
    Fixtures fx; Fixtures.Graph g; String ref;

    @BeforeEach void setUp() {
        fx = new Fixtures(jdbc);
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        g = new Fixtures.Graph(c, w, i, fx.attempt(i, w, 50_000, "INITIATED", "NOT_CREDITED"));
        ref = jdbc.sql("select provider_reference from payment_attempts where id = ?").param(g.attemptId()).query(String.class).single();
    }

    ProviderPaymentSnapshot snap(String status) {
        var parts = status.split("\\+");                                        // e.g. SUCCEEDED+REVERSED
        return new ProviderPaymentSnapshot(ref, g.attemptId().toString(), 50_000, "INR", ProviderStatus.valueOf(parts[0]),
                                           parts.length > 1 ? RecoveryEvidence.valueOf(parts[1]) : RecoveryEvidence.NONE);
    }

    String facts() {
        return jdbc.sql("select provider_status || '/' || wallet_status || '/' || recovery_status from payment_attempts where id = ?")
            .param(g.attemptId()).query(String.class).single();
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
        PENDING SUCCEEDED                                   | SUCCEEDED/CREDITED/NONE          | 1 | 0
        SUCCEEDED PENDING UNKNOWN                           | SUCCEEDED/CREDITED/NONE          | 1 | 0
        SUCCEEDED SUCCEEDED SUCCEEDED                       | SUCCEEDED/CREDITED/NONE          | 1 | 0
        UNKNOWN PENDING FAILED                              | FAILED/NOT_CREDITED/NONE         | 0 | 0
        FAILED SUCCEEDED                                    | FAILED/NOT_CREDITED/ESCALATED    | 0 | 0
        FAILED PENDING                                      | FAILED/NOT_CREDITED/NONE         | 0 | 0
        SUCCEEDED FAILED                                    | SUCCEEDED/CREDITED/ESCALATED     | 1 | 0
        SUCCEEDED FAILED SUCCEEDED PENDING                  | SUCCEEDED/CREDITED/ESCALATED     | 1 | 0
        SUCCEEDED+REVERSED SUCCEEDED                        | SUCCEEDED/NOT_CREDITED/REVERSED  | 0 | 0
        SUCCEEDED SUCCEEDED+REVERSED                        | SUCCEEDED/REVERSED/REVERSED      | 1 | 1
        SUCCEEDED SUCCEEDED+REVERSED SUCCEEDED+REVERSED     | SUCCEEDED/REVERSED/REVERSED      | 1 | 1
        PENDING SUCCEEDED+REFUNDED PENDING                  | SUCCEEDED/NOT_CREDITED/REFUNDED  | 0 | 0
        SUCCEEDED SUCCEEDED+REFUND_PENDING SUCCEEDED+REFUNDED SUCCEEDED+REFUND_PENDING | SUCCEEDED/REVERSED/REFUNDED | 1 | 1
        SUCCEEDED+REFUND_PENDING SUCCEEDED                  | SUCCEEDED/NOT_CREDITED/REFUND_PENDING | 0 | 0
        """)
    void evidenceInAnyOrderOnlyMovesForward(String sequence, String expected, int credits, int reversals) {
        for (String s : sequence.split(" ")) settlement.settle(g.attemptId(), snap(s), "TEST");
        assertThat(facts()).isEqualTo(expected);
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(credits);
        assertThat(fx.entries(g.attemptId(), "REVERSAL")).isEqualTo(reversals);
        assertThat(fx.balance(g.walletId())).isEqualTo((credits - reversals) * 50_000L);   // the ledger nets out, never negative
    }

    @Test void aSnapshotForAnotherProviderReferenceIsQuarantinedAndNeverCredits() {
        var other = new ProviderPaymentSnapshot("SIM-OTHER000", g.attemptId().toString(), 50_000, "INR", ProviderStatus.SUCCEEDED, RecoveryEvidence.NONE);
        assertThat(settlement.settle(g.attemptId(), other, "TEST").quarantined()).isTrue();
        settlement.settle(g.attemptId(), snap("SUCCEEDED"), "TEST");            // the genuine success after the dispute
        assertThat(facts()).isEqualTo("SUCCEEDED/NOT_CREDITED/ESCALATED");       // escalation is a hard stop for auto-credit
        assertThat(fx.balance(g.walletId())).isZero();
    }

    /** A webhook and a customer's status check racing on the same success: one ledger entry, no deadlock. */
    @Test void concurrentWebhookAndLookupSettlementsCreditOnce() throws Exception {
        var start = new CountDownLatch(1);
        List<Future<?>> done = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String source : new String[] {"WEBHOOK", "LOOKUP", "WEBHOOK", "LOOKUP", "WEBHOOK", "LOOKUP"})
                done.add(pool.submit(() -> { start.await(); return settlement.settle(g.attemptId(), snap("SUCCEEDED"), source); }));
            start.countDown();
        }
        for (var f : done) f.get();
        assertThat(facts()).isEqualTo("SUCCEEDED/CREDITED/NONE");
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isEqualTo(50_000);
    }

    /**
     * §15: the unique (attempt_id, entry_type) constraint is the final protection. Even if the attempt's own status had
     * lost track of a credit, a second CREDIT row cannot be written: the credit rolls back whole (balance included) and
     * the attempt surfaces as CREDIT_EXCEPTION for reconciliation instead of paying twice.
     */
    @Test void theLedgerConstraintIsTheFinalBackstopAgainstADoubleCredit() {
        settlement.settle(g.attemptId(), snap("PENDING"), "TEST");
        jdbc.sql("update payment_attempts set provider_status = 'SUCCEEDED' where id = ?").param(g.attemptId()).update();
        jdbc.sql("insert into wallet_entries(id,wallet_id,attempt_id,entry_type,amount_paise,balance_after_paise) values (?,?,?,'CREDIT',50000,50000)")
            .params(UUID.randomUUID(), g.walletId(), g.attemptId()).update();          // ledger already holds the credit

        settlement.creditSafely(g.attemptId());

        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isZero();                            // the cached-balance update rolled back too
        assertThat(facts()).isEqualTo("SUCCEEDED/CREDIT_EXCEPTION/RECONCILIATION_PENDING");
        assertThat(jdbc.sql("select action from audit_events where entity_id = ?").param(g.attemptId()).query(String.class).list())
            .contains("WALLET_CREDIT_FAILED");
    }
}
