package com.payshield.payment.state;

import static com.payshield.payment.state.CustomerView.*;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** Rows mirror spec §10's example table. Truthfulness: "paid"/"returned" only from verified facts. */
class CustomerViewTest {
    private static final Set<String> CSS_TONES = Set.of("success", "warning", "danger", "pending", "unknown", "neutral");

    /** Exact customer copy; rows marked §10 are verbatim from the spec's payment-state table. */
    private static final Map<CustomerView, String> COPY = Map.ofEntries(
            entry(AWAITING_PAYMENT, "Check payment health, then pay to add money."),
            entry(VERIFYING, "Payment status is being verified. Do not retry this top-up yet."), // §10
            entry(PENDING, "Payment confirmation pending."), // §10
            entry(PAID_CREDIT_PENDING, "Payment confirmed; wallet credit is being resolved."), // §10
            entry(COMPLETED, "Wallet credited successfully."), // §10
            entry(FAILED, "Payment failed; check reversal status if money was deducted."), // §10
            entry(REVERSED, "Reversal confirmed by the provider."),
            entry(REFUND_PENDING, "Refund requested; not yet confirmed by the provider."),
            entry(REFUNDED, "Refund confirmed by the provider."), // §10
            entry(UNDER_REVIEW, "Our team is reviewing this payment. Do not pay again for this top-up."),
            entry(EXPIRED, "This top-up expired before payment. Start a new one."));

    /** Only these views may tell the customer money moved; each rests on verified provider/ledger evidence. */
    private static final Set<CustomerView> VERIFIED_OUTCOMES = Set.of(COMPLETED, PAID_CREDIT_PENDING, REVERSED, REFUNDED);

    /** Words that claim money moved, unless explicitly negated ("not yet confirmed"). */
    private static final Pattern OUTCOME_CLAIM =
            Pattern.compile("(?<!not yet )\\b(credited|confirmed|returned|refunded|received|paid|success\\w*|reversed)\\b");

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
        "SUCCEEDED, CREDITED,         ESCALATED,              UNDER_REVIEW",
        "SUCCEEDED, REVERSED,         NONE,                   UNDER_REVIEW",
        "SUCCEEDED, REVERSED,         RECONCILIATION_PENDING, UNDER_REVIEW"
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
    /**
     * Every escalation is contradicted provider evidence (and an escalated attempt is never credited automatically), so a
     * credit that predates the escalation is disputed: never "Completed" while a person reviews it (decisions.md, Task 3.2).
     */
    void escalatedIsAlwaysUnderReview() {
        for (ProviderStatus p : ProviderStatus.values())
            for (WalletStatus w : WalletStatus.values())
                assertThat(CustomerView.derive(p, w, RecoveryStatus.ESCALATED)).as(p + "/" + w).isEqualTo(CustomerView.UNDER_REVIEW);
    }

    @ParameterizedTest
    @EnumSource(CustomerView.class)
    void presentationMatchesStatusPillContract(CustomerView view) {
        assertThat(view.getTone()).isIn(CSS_TONES);
        assertThat(view.getIcon()).startsWith("bi-");
        assertThat(view.getLabel()).isNotBlank();
        assertThat(view.getMessage()).isNotBlank();
    }

    @ParameterizedTest
    @EnumSource(CustomerView.class)
    void copyIsPinned(CustomerView view) {
        assertThat(view.message).isEqualTo(COPY.get(view));
    }

    @ParameterizedTest
    @EnumSource(CustomerView.class)
    void onlyVerifiedOutcomeViewsClaimMoneyMoved(CustomerView view) {
        String copy = (view.label + " " + view.message).toLowerCase(Locale.ROOT);
        if (!VERIFIED_OUTCOMES.contains(view)) assertThat(copy).doesNotContainPattern(OUTCOME_CLAIM);
        assertThat(copy.contains("refund confirmed")).as("refund confirmed").isEqualTo(view == REFUNDED);
        assertThat(copy.contains("reversal confirmed")).as("reversal confirmed").isEqualTo(view == REVERSED);
    }
}
