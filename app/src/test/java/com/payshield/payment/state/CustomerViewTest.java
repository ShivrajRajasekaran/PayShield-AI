package com.payshield.payment.state;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** Rows mirror spec §10's example table. Truthfulness: "paid"/"returned" only from verified facts. */
class CustomerViewTest {
    private static final Set<String> CSS_TONES = Set.of("success", "warning", "danger", "pending", "unknown", "neutral");

    @ParameterizedTest(name = "{0}/{1}/{2} -> {3}")
    @CsvSource({
        "UNKNOWN,   NOT_CREDITED,     NONE,                   VERIFYING",
        "NOT_STARTED, NOT_CREDITED,   NONE,                   VERIFYING",
        "PENDING,   NOT_CREDITED,     NONE,                   PENDING",
        "SUCCEEDED, NOT_CREDITED,     RECONCILIATION_PENDING, PAID_CREDIT_PENDING",
        "SUCCEEDED, CREDIT_EXCEPTION, RECONCILIATION_PENDING, PAID_CREDIT_PENDING",
        "SUCCEEDED, CREDITED,         NONE,                   COMPLETED",
        "FAILED,    NOT_CREDITED,     NONE,                   FAILED",
        "SUCCEEDED, REVERSED,         REFUNDED,               REFUNDED",
        "SUCCEEDED, NOT_CREDITED,     REFUNDED,               REFUNDED",
        "SUCCEEDED, REVERSED,         REVERSED,               REVERSED",
        "SUCCEEDED, CREDITED,         REFUND_PENDING,         REFUND_PENDING",
        "UNKNOWN,   NOT_CREDITED,     ESCALATED,              UNDER_REVIEW",
        "SUCCEEDED, CREDITED,         ESCALATED,              COMPLETED"
    })
    void derivesFromVerifiedFacts(ProviderStatus p, WalletStatus w, RecoveryStatus r, CustomerView expected) {
        assertThat(CustomerView.derive(p, w, r)).isEqualTo(expected);
    }

    @Test
    void everyCombinationDerivesAViewAndOnlyVerifiedFactsClaimMoneyOutcomes() {
        for (ProviderStatus p : ProviderStatus.values())
            for (WalletStatus w : WalletStatus.values())
                for (RecoveryStatus r : RecoveryStatus.values()) {
                    CustomerView view = CustomerView.derive(p, w, r);
                    String combo = p + "/" + w + "/" + r;
                    assertThat(view).as(combo).isNotNull();
                    if (view == CustomerView.COMPLETED)
                        assertThat(p == ProviderStatus.SUCCEEDED && w == WalletStatus.CREDITED).as(combo).isTrue();
                    if (view == CustomerView.PAID_CREDIT_PENDING) assertThat(p).as(combo).isEqualTo(ProviderStatus.SUCCEEDED);
                    if (view == CustomerView.REFUNDED) assertThat(r).as(combo).isEqualTo(RecoveryStatus.REFUNDED);
                    if (view == CustomerView.REVERSED) assertThat(r).as(combo).isEqualTo(RecoveryStatus.REVERSED);
                }
    }

    @Test
    void escalatedIsUnderReviewUnlessVerifiedCredited() {
        for (ProviderStatus p : ProviderStatus.values())
            for (WalletStatus w : WalletStatus.values()) {
                CustomerView expected = p == ProviderStatus.SUCCEEDED && w == WalletStatus.CREDITED
                        ? CustomerView.COMPLETED : CustomerView.UNDER_REVIEW;
                assertThat(CustomerView.derive(p, w, RecoveryStatus.ESCALATED)).as(p + "/" + w).isEqualTo(expected);
            }
    }

    @ParameterizedTest
    @EnumSource(CustomerView.class)
    void presentationMatchesStatusPillContract(CustomerView view) {
        assertThat(view.getTone()).isIn(CSS_TONES);
        assertThat(view.getIcon()).startsWith("bi-");
        assertThat(view.getLabel()).isNotBlank();
        assertThat(view.getMessage()).isNotBlank();
    }
}
