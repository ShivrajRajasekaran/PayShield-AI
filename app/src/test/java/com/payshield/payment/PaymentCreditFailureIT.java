package com.payshield.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.payshield.wallet.CreditFaultHook;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/**
 * State commit and credit are separate transactions: a failed credit leaves a verified, visible CREDIT_EXCEPTION that the
 * next status check repairs WITHOUT asking the provider again. Registers a fault hook, so this class has its OWN Spring
 * context (and PostgreSQL container) — the only payment IT that does.
 */
@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
@Import(PaymentCreditFailureIT.FailFirstCredit.class)
class PaymentCreditFailureIT extends PaymentApiTestSupport {

    @TestConfiguration(proxyBeanMethods = false)
    static class FailFirstCredit {
        @Bean CreditFaultHook failFirstCredit() {
            var armed = new AtomicBoolean(true);
            return attempt -> { if (armed.getAndSet(false)) throw new IllegalArgumentException("injected credit fault"); };
        }
    }

    @Test void failedCreditIsRetriedOnTheNextStatusCheckWithoutAProviderCall(CapturedOutput out) throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);
        stubLookup(attempt, "SUCCEEDED", 50_000);
        statusCheck(intent).andExpect(jsonPath("$.view").value("PAID_CREDIT_PENDING"));
        assertThat(attemptColumn(attempt, "wallet_status")).isEqualTo("CREDIT_EXCEPTION");
        assertThat(audits(attempt, "WALLET_CREDIT_FAILED")).isEqualTo(1);
        assertThat(fx.balance(wallet)).isZero();
        assertThat(out.getAll()).contains("wallet credit failed attempt=" + attempt + " cause=IllegalArgumentException")
                                .doesNotContain("injected credit fault");                    // class chain only, never messages

        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(jsonPath("$.view").value("COMPLETED"));
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        PROVIDER.verify(1, getRequestedFor(urlEqualTo("/sim/v1/payments/" + attempt)));
    }
}
