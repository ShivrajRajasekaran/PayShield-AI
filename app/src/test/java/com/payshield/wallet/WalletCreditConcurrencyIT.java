package com.payshield.wallet;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.support.Fixtures;
import com.payshield.support.IntegrationTestBase;
import com.payshield.wallet.WalletCreditService.Outcome;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Exactly-once credit under real contention (row locks, not luck). The DB backstop uq(attempt_id, entry_type) on its own
 * is proven in SchemaConstraintsIT.walletEntryIsUniquePerAttemptAndType.
 */
@Timeout(60)
class WalletCreditConcurrencyIT extends IntegrationTestBase {
    @Autowired WalletCreditService credit; @Autowired JdbcClient jdbc;
    Fixtures fx;

    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    /** Every attempt id in {@code attemptIds} is credited by {@code callersEach} threads released together by one gate. */
    List<Outcome> creditConcurrently(int callersEach, UUID... attemptIds) throws InterruptedException {
        int threads = callersEach * attemptIds.length;
        var ready = new CountDownLatch(threads); var start = new CountDownLatch(1);
        List<Future<Outcome>> futures = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                UUID id = attemptIds[i % attemptIds.length];
                futures.add(pool.submit(() -> { ready.countDown(); start.await(); return credit.creditVerifiedAttempt(id); }));
            }
            ready.await();                 // all threads parked on the gate ...
            start.countDown();             // ... then released at once
        }
        return futures.stream().map(f -> {
            try { return f.get(); } catch (InterruptedException | ExecutionException e) { throw new AssertionError(e); }
        }).toList();
    }

    String intentStatus(UUID intentId) {
        return jdbc.sql("select status from topup_intents where id = ?").param(intentId).query(String.class).single();
    }

    int audits(UUID attemptId) {
        return jdbc.sql("select count(*) from audit_events where entity_id = ? and action = 'WALLET_CREDITED'")
            .param(attemptId).query(Integer.class).single();
    }

    @Test void concurrentCreditsPostExactlyOneEntry() throws Exception {
        var g = fx.succeededUncredited(50_000);
        int threads = 8;

        var outcomes = creditConcurrently(threads, g.attemptId());

        assertThat(outcomes).containsOnlyOnce(Outcome.CREDITED);
        assertThat(outcomes).filteredOn(o -> o == Outcome.ALREADY_CREDITED).hasSize(threads - 1);
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isEqualTo(50_000);
        assertThat(intentStatus(g.intentId())).isEqualTo("CLOSED");
        assertThat(audits(g.attemptId())).isEqualTo(1);
        assertThat(jdbc.sql("select wallet_status from payment_attempts where id = ?").param(g.attemptId()).query(String.class).single())
            .isEqualTo("CREDITED");
    }

    /** Two attempts contend for the same wallet row; intent → attempt → wallet ordering means no deadlock, no lost update. */
    @Test void concurrentCreditsOfTwoAttemptsOnOneWalletLoseNoUpdate() throws Exception {
        var a = fx.succeededUncredited(30_000);
        var b = fx.succeededUncredited(a.customerId(), a.walletId(), 20_000);

        var outcomes = creditConcurrently(4, a.attemptId(), b.attemptId());

        assertThat(outcomes).filteredOn(o -> o == Outcome.CREDITED).hasSize(2);
        assertThat(outcomes).filteredOn(o -> o == Outcome.ALREADY_CREDITED).hasSize(6);
        assertThat(fx.balance(a.walletId())).isEqualTo(50_000);
        assertThat(jdbc.sql("select count(*) from wallet_entries where wallet_id = ?").param(a.walletId()).query(Integer.class).single())
            .isEqualTo(2);
        assertThat(jdbc.sql("select max(balance_after_paise) from wallet_entries where wallet_id = ?").param(a.walletId())
            .query(Long.class).single()).isEqualTo(50_000);
        assertThat(List.of(intentStatus(a.intentId()), intentStatus(b.intentId()))).containsOnly("CLOSED");
        assertThat(audits(a.attemptId()) + audits(b.attemptId())).isEqualTo(2);
    }

    @Test void refusesUnverifiedAttempt() {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        var a = fx.attempt(i, w, 50_000, "PENDING", "NOT_CREDITED");
        assertThat(credit.creditVerifiedAttempt(a)).isEqualTo(Outcome.NOT_ELIGIBLE);
        assertThat(fx.balance(w)).isZero();
        assertThat(fx.entries(a, "CREDIT")).isZero();
        assertThat(intentStatus(i)).isEqualTo("PAYING");
        assertThat(audits(a)).isZero();
    }

    /** Week-1 hard stop, enforced under the row locks: an escalated attempt is never credited automatically. */
    @Test void refusesEscalatedAttempt() {
        var g = fx.succeededUncredited(50_000);
        jdbc.sql("update payment_attempts set recovery_status = 'ESCALATED' where id = ?").param(g.attemptId()).update();
        assertThat(credit.creditVerifiedAttempt(g.attemptId())).isEqualTo(Outcome.NOT_ELIGIBLE);
        assertThat(fx.balance(g.walletId())).isZero();
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isZero();
        assertThat(intentStatus(g.intentId())).isEqualTo("PAYING");
        assertThat(audits(g.attemptId())).isZero();
        assertThat(jdbc.sql("select wallet_status from payment_attempts where id = ?").param(g.attemptId()).query(String.class).single())
            .isEqualTo("NOT_CREDITED");
    }

    /** The retry path after a failed credit: reconciliation re-runs the same exactly-once credit and resolves the case. */
    @Test void creditsAnAttemptRecoveringFromCreditException() {
        var g = fx.succeededUncredited(50_000);
        jdbc.sql("""
            update payment_attempts set wallet_status = 'CREDIT_EXCEPTION', recovery_status = 'RECONCILIATION_PENDING',
                   next_check_at = now() + interval '1 minute' where id = ?""").param(g.attemptId()).update();

        assertThat(credit.creditVerifiedAttempt(g.attemptId())).isEqualTo(Outcome.CREDITED);

        var row = jdbc.sql("select wallet_status, recovery_status, next_check_at is null as cleared from payment_attempts where id = ?")
            .param(g.attemptId()).query((rs, n) -> List.of(rs.getString(1), rs.getString(2), rs.getBoolean(3))).single();
        assertThat(row).containsExactly("CREDITED", "NONE", true);
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isEqualTo(50_000);
    }
}
