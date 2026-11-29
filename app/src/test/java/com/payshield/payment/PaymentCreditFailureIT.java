package com.payshield.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.payshield.reconciliation.ReconciliationJob;
import com.payshield.support.FaultHooksTestConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;

/**
 * State commit and credit are separate transactions: a failed credit leaves a verified, visible CREDIT_EXCEPTION that the
 * next status check repairs WITHOUT asking the provider again. Registers a fault hook, so this class has its OWN Spring
 * context (and PostgreSQL container) — the only payment IT that does.
 */
@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
@Import(FaultHooksTestConfiguration.class)
class PaymentCreditFailureIT extends PaymentApiTestSupport {
    static final long AMOUNT = FaultHooksTestConfiguration.WALLET_DB_FAIL_PAISE;      // ₹500.12: first credit fails
    @Autowired ReconciliationJob reconciliation;

    @Test void failedCreditIsRetriedOnTheNextStatusCheckWithoutAProviderCall(CapturedOutput out) throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(AMOUNT);
        pay(intent);
        String attempt = attemptId(intent);
        stubLookup(attempt, "SUCCEEDED", AMOUNT);
        statusCheck(intent).andExpect(jsonPath("$.view").value("PAID_CREDIT_PENDING"));
        assertThat(attemptColumn(attempt, "wallet_status")).isEqualTo("CREDIT_EXCEPTION");
        assertThat(audits(attempt, "WALLET_CREDIT_FAILED")).isEqualTo(1);
        assertThat(fx.balance(wallet)).isZero();
        assertThat(out.getAll()).contains("wallet credit failed attempt=" + attempt + " cause=IllegalArgumentException")
                                .doesNotContain("simulated wallet DB failure");              // class chain only, never messages

        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(jsonPath("$.view").value("COMPLETED"));
        assertThat(fx.balance(wallet)).isEqualTo(AMOUNT);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        PROVIDER.verify(1, getRequestedFor(urlEqualTo("/sim/v1/payments/" + attempt)));
    }

    /**
     * §17 "Wallet DB failure after verified provider success → credit remains pending; reconciliation retries safely":
     * the customer never presses anything. The webhook-verified success survives the failed credit (separate transactions),
     * the due-sweep opens a CREDIT_PENDING case, and the worker credits exactly once WITHOUT asking the provider again.
     */
    @Test void aWalletDbFailureAfterAVerifiedSuccessIsRepairedByReconciliationExactlyOnce() throws Exception {
        clock.advance(Duration.ofDays(-30));                     // a slot of time no other IT's due attempts occupy
        stubAccepted("SUCCEEDED");                              // verified success in the initiation answer itself
        String intent = createIntent(AMOUNT);
        pay(intent).andExpect(jsonPath("$.view").value("PAID_CREDIT_PENDING"));
        String attempt = attemptId(intent);
        assertThat(attemptColumn(attempt, "provider_status") + "/" + attemptColumn(attempt, "wallet_status") + "/" + attemptColumn(attempt, "recovery_status"))
            .isEqualTo("SUCCEEDED/CREDIT_EXCEPTION/RECONCILIATION_PENDING");
        assertThat(fx.balance(wallet)).isZero();

        reconciliation.runOnce();                                // not due yet: the retry waits for its backoff
        assertThat(fx.balance(wallet)).isZero();
        clock.advance(Duration.ofSeconds(6));
        reconciliation.runOnce();
        reconciliation.runOnce();                                // a second run must not credit again

        assertThat(fx.balance(wallet)).isEqualTo(AMOUNT);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        assertThat(attemptColumn(attempt, "wallet_status") + "/" + attemptColumn(attempt, "recovery_status")).isEqualTo("CREDITED/NONE");
        assertThat(jdbc.sql("select status || ':' || reason from reconciliation_cases where attempt_id = ?::uuid").param(attempt)
            .query(String.class).single()).isEqualTo("RESOLVED:CREDIT_PENDING");
        PROVIDER.verify(0, getRequestedFor(urlEqualTo("/sim/v1/payments/" + attempt)));   // success was already verified
    }
}
