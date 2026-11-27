package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payshield.payment.state.ProviderStatus;
import com.payshield.payment.state.RecoveryStatus;
import com.payshield.payment.state.TransitionResult;
import com.payshield.payment.state.WalletStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

class PaymentAttemptTest {
    static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z"), T1 = T0.plusSeconds(5);

    static PaymentAttempt fresh() {
        var intent = TopupIntent.open(UUID.randomUUID(), UUID.randomUUID(), 50_000, "idem-key-1234", "0".repeat(64), T0, T0.plus(Duration.ofMinutes(15)));
        return PaymentAttempt.start(intent, null, "simupi", T0);
    }

    /** Drives a fresh attempt to the given state through its public methods only. */
    static PaymentAttempt in(ProviderStatus p, WalletStatus w, RecoveryStatus r) {
        var a = fresh();
        if (p != ProviderStatus.NOT_STARTED) a.applyProviderStatus(p, T0);
        switch (w) {
            case NOT_CREDITED -> {}
            case CREDITED -> a.markWalletCredited(T0);
            case CREDIT_EXCEPTION -> a.markCreditException(T0, T1);
            case REVERSED -> a.markWalletReversed(T0);
        }
        a.setRecovery(r, T0);
        return a;
    }

    @Test void startDefaults() {
        var a = fresh();
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.NOT_STARTED);
        assertThat(a.getWalletStatus()).isEqualTo(WalletStatus.NOT_CREDITED);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.NONE);
        assertThat(a.getIdempotencyKey()).isEqualTo("ps-" + a.getId()).matches("^[A-Za-z0-9-]{8,64}$");
        assertThat(a.getAmountPaise()).isEqualTo(50_000);
        assertThat(a.getCurrency()).isEqualTo("INR");
        assertThat(a.getProviderVerifiedAt()).isNull();
        assertThat(a.getNextCheckAt()).isNull();
    }

    @ParameterizedTest @EnumSource(value = ProviderStatus.class, names = {"SUCCEEDED", "FAILED"})
    void terminalStatusRecordsVerificationAndClearsNextCheck(ProviderStatus terminal) {
        var a = fresh();
        a.scheduleCheck(T1);
        assertThat(a.applyProviderStatus(terminal, T1)).isEqualTo(TransitionResult.APPLIED);
        assertThat(a.getProviderVerifiedAt()).isEqualTo(T1);
        assertThat(a.getNextCheckAt()).isNull();
    }

    @Test void nonTerminalStatusDoesNotClaimVerification() {
        var a = fresh();
        a.scheduleCheck(T1);
        a.applyProviderStatus(ProviderStatus.PENDING, T1);
        assertThat(a.getProviderVerifiedAt()).isNull();
        assertThat(a.getNextCheckAt()).isEqualTo(T1);
    }

    @Test void regressionIsRejectedAndLeavesStateUntouched() {
        var a = fresh();
        a.applyProviderStatus(ProviderStatus.SUCCEEDED, T0);
        assertThat(a.applyProviderStatus(ProviderStatus.PENDING, T1)).isEqualTo(TransitionResult.REJECTED_REGRESSION);
        assertThat(a.applyProviderStatus(ProviderStatus.FAILED, T1)).isEqualTo(TransitionResult.CONFLICT);
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.SUCCEEDED);
        assertThat(a.getProviderVerifiedAt()).isEqualTo(T0);
    }

    /** The ONLY credit-eligible states: verified success, not yet credited, no money-returning recovery under way. */
    static final Set<String> ELIGIBLE = Set.of(
            "SUCCEEDED/NOT_CREDITED/NONE", "SUCCEEDED/NOT_CREDITED/RECONCILIATION_PENDING", "SUCCEEDED/NOT_CREDITED/ESCALATED",
            "SUCCEEDED/CREDIT_EXCEPTION/NONE", "SUCCEEDED/CREDIT_EXCEPTION/RECONCILIATION_PENDING", "SUCCEEDED/CREDIT_EXCEPTION/ESCALATED");

    static Stream<String> allStates() {
        return Stream.of(ProviderStatus.values()).flatMap(p -> Stream.of(WalletStatus.values()).flatMap(w ->
                Stream.of(RecoveryStatus.values()).map(r -> p + "/" + w + "/" + r)));
    }

    @ParameterizedTest @MethodSource("allStates")
    void creditEligibilityTruthTable(String state) {
        var s = state.split("/");
        var a = in(ProviderStatus.valueOf(s[0]), WalletStatus.valueOf(s[1]), RecoveryStatus.valueOf(s[2]));
        assertThat(a.isCreditEligible()).isEqualTo(ELIGIBLE.contains(state));
    }

    @Test void markWalletCreditedResolvesPendingReconciliation() {
        var a = in(ProviderStatus.SUCCEEDED, WalletStatus.CREDIT_EXCEPTION, RecoveryStatus.RECONCILIATION_PENDING);
        a.markWalletCredited(T1);
        assertThat(a.getWalletStatus()).isEqualTo(WalletStatus.CREDITED);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.NONE);
        assertThat(a.getNextCheckAt()).isNull();
    }

    @Test void markWalletCreditedKeepsEscalation() {
        var a = in(ProviderStatus.SUCCEEDED, WalletStatus.NOT_CREDITED, RecoveryStatus.ESCALATED);
        a.markWalletCredited(T1);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.ESCALATED);
    }

    @ParameterizedTest @EnumSource(RecoveryStatus.class)
    void escalateOnlyFromNoneOrReconciliationPending(RecoveryStatus from) {
        var a = in(ProviderStatus.UNKNOWN, WalletStatus.NOT_CREDITED, from);
        a.escalate(T1);
        boolean escalates = from == RecoveryStatus.NONE || from == RecoveryStatus.RECONCILIATION_PENDING;
        assertThat(a.getRecoveryStatus()).isEqualTo(escalates ? RecoveryStatus.ESCALATED : from);
    }

    @Test void providerReferenceIsBoundOnce() {
        var a = fresh();
        a.bindProviderReference("SIM-AAAA1111");
        a.bindProviderReference("SIM-AAAA1111");                       // idempotent re-bind
        assertThatThrownBy(() -> a.bindProviderReference("SIM-BBBB2222")).isInstanceOf(IllegalStateException.class);
        assertThat(a.getProviderReference()).isEqualTo("SIM-AAAA1111");
    }

    @Test void acceptedSchedulesConfirmationCheckWhileUnresolved() {
        var a = fresh();
        a.accepted("SIM-AAAA1111", T0, T1);
        assertThat(a.getInitiatedAt()).isEqualTo(T0);
        assertThat(a.getNextCheckAt()).isEqualTo(T1);
    }

    @Test void indeterminateMovesToUnknownAndPendingReconciliation() {
        var a = fresh();
        a.indeterminate(T0, T1);
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.UNKNOWN);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.RECONCILIATION_PENDING);
        assertThat(a.getNextCheckAt()).isEqualTo(T1);
    }

    /** A timeout answer processed after the webhook already verified the payment must not reopen it. */
    @Test void lateIndeterminateNeverReopensVerifiedOrEscalatedAttempt() {
        var a = in(ProviderStatus.SUCCEEDED, WalletStatus.CREDITED, RecoveryStatus.ESCALATED);
        a.indeterminate(T1, T1.plusSeconds(30));
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.SUCCEEDED);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.ESCALATED);
        assertThat(a.getNextCheckAt()).isNull();
    }

    @Test void rejectedFailsTheAttempt() {
        var a = fresh();
        a.rejected(T0);
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.FAILED);
        assertThat(a.getProviderVerifiedAt()).isEqualTo(T0);
    }
}
