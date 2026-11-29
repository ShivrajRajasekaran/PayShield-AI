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
    static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z"), T1 = T0.plusSeconds(5), T2 = T0.plusSeconds(60);

    static PaymentAttempt fresh() {
        var intent = TopupIntent.open(UUID.randomUUID(), UUID.randomUUID(), 50_000, "idem-key-1234", "0".repeat(64), T0, T0.plus(Duration.ofMinutes(15)));
        return PaymentAttempt.start(intent, null, "simupi", T0);
    }

    /** Drives a fresh attempt to a REACHABLE state through its public (guarded) methods only. */
    static PaymentAttempt in(ProviderStatus p, WalletStatus w, RecoveryStatus r) {
        var a = fresh();
        if (p != ProviderStatus.NOT_STARTED) a.applyProviderStatus(p, T0);
        switch (w) {
            case NOT_CREDITED -> {}
            case CREDITED -> a.markWalletCredited(T0);
            case CREDIT_EXCEPTION -> a.markCreditException(T0, T1);
            case REVERSED -> { a.markWalletCredited(T0); a.markWalletReversed(T0); }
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
        assertThat(a.getInitiationOutcome()).isNull();
        assertThat(a.getProviderVerifiedAt()).isNull();
        assertThat(a.getNextCheckAt()).isNull();
    }

    // ------------------------------------------------------------------ provider status

    @ParameterizedTest @EnumSource(value = ProviderStatus.class, names = {"SUCCEEDED", "FAILED"})
    void terminalStatusRecordsVerification(ProviderStatus terminal) {
        var a = fresh();
        assertThat(a.applyProviderStatus(terminal, T1)).isEqualTo(TransitionResult.APPLIED);
        assertThat(a.getProviderVerifiedAt()).isEqualTo(T1);
    }

    @Test void failedClearsNextCheck() {
        var a = fresh();
        a.scheduleCheck(T2);
        a.applyProviderStatus(ProviderStatus.FAILED, T1);
        assertThat(a.getNextCheckAt()).isNull();
    }

    /** A crash between committing SUCCEEDED and crediting must still leave the attempt on the due-sweep. */
    @Test void succeededSchedulesCreditSafetyNet() {
        var a = fresh();
        a.applyProviderStatus(ProviderStatus.SUCCEEDED, T1);
        assertThat(PaymentAttempt.CREDIT_SAFETY_NET).isEqualTo(Duration.ofSeconds(30));
        assertThat(a.getNextCheckAt()).isEqualTo(T1.plus(PaymentAttempt.CREDIT_SAFETY_NET));
    }

    @Test void succeededKeepsAnEarlierScheduledCheck() {
        var a = fresh();
        a.scheduleCheck(T1);
        a.applyProviderStatus(ProviderStatus.SUCCEEDED, T1);
        assertThat(a.getNextCheckAt()).isEqualTo(T1);
    }

    /** A far-off confirmation check must not delay the credit safety net. */
    @Test void succeededPullsALaterScheduledCheckForwardToTheSafetyNet() {
        var a = fresh();
        a.scheduleCheck(T2);                                          // T0+60s > T1+30s
        a.applyProviderStatus(ProviderStatus.SUCCEEDED, T1);
        assertThat(a.getNextCheckAt()).isEqualTo(T1.plus(PaymentAttempt.CREDIT_SAFETY_NET));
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

    // ------------------------------------------------------------------ credit eligibility & wallet status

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
        assertThat(PaymentAttempt.isCreditEligible(ProviderStatus.valueOf(s[0]), WalletStatus.valueOf(s[1]), RecoveryStatus.valueOf(s[2])))
                .isEqualTo(ELIGIBLE.contains(state));
    }

    @Test void instanceEligibilityUsesCurrentState() {
        assertThat(fresh().isCreditEligible()).isFalse();
        assertThat(in(ProviderStatus.SUCCEEDED, WalletStatus.NOT_CREDITED, RecoveryStatus.NONE).isCreditEligible()).isTrue();
        assertThat(in(ProviderStatus.SUCCEEDED, WalletStatus.CREDITED, RecoveryStatus.NONE).isCreditEligible()).isFalse();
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

    /** A credit failure must not quietly de-escalate (or override a money-returning recovery). */
    @Test void markCreditExceptionKeepsEscalation() {
        var a = in(ProviderStatus.SUCCEEDED, WalletStatus.NOT_CREDITED, RecoveryStatus.ESCALATED);
        a.markCreditException(T1, T2);
        assertThat(a.getWalletStatus()).isEqualTo(WalletStatus.CREDIT_EXCEPTION);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.ESCALATED);
        assertThat(a.getNextCheckAt()).isEqualTo(T2);
    }

    /** Wallet credit state is monotonic: a credit (or its reversal) is never downgraded to "failed", and only success is creditable. */
    @ParameterizedTest @EnumSource(value = WalletStatus.class, names = {"CREDITED", "REVERSED"})
    void markCreditExceptionNeverDowngradesACredit(WalletStatus from) {
        var a = in(ProviderStatus.SUCCEEDED, from, RecoveryStatus.NONE);
        assertThatThrownBy(() -> a.markCreditException(T1, T2)).isInstanceOf(IllegalStateException.class);
        assertThat(a.getWalletStatus()).isEqualTo(from);
    }

    @ParameterizedTest @EnumSource(value = ProviderStatus.class, names = "SUCCEEDED", mode = EnumSource.Mode.EXCLUDE)
    void aCreditExceptionRequiresVerifiedSuccess(ProviderStatus p) {
        var a = in(p, WalletStatus.NOT_CREDITED, RecoveryStatus.NONE);
        assertThatThrownBy(() -> a.markCreditException(T1, T2)).isInstanceOf(IllegalStateException.class);
        assertThat(a.getWalletStatus()).isEqualTo(WalletStatus.NOT_CREDITED);
    }

    @Test void aRepeatedCreditFailureStaysACreditException() {
        var a = in(ProviderStatus.SUCCEEDED, WalletStatus.CREDIT_EXCEPTION, RecoveryStatus.RECONCILIATION_PENDING);
        a.markCreditException(T1, T2);
        assertThat(a.getWalletStatus()).isEqualTo(WalletStatus.CREDIT_EXCEPTION);
    }

    @Test void markCreditExceptionOpensReconciliationFromNone() {
        var a = in(ProviderStatus.SUCCEEDED, WalletStatus.NOT_CREDITED, RecoveryStatus.NONE);
        a.markCreditException(T1, T2);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.RECONCILIATION_PENDING);
    }

    @Test void markWalletCreditedRefusesIneligibleAttempt() {
        assertThatThrownBy(() -> fresh().markWalletCredited(T1)).isInstanceOf(IllegalStateException.class);
        var credited = in(ProviderStatus.SUCCEEDED, WalletStatus.CREDITED, RecoveryStatus.NONE);
        assertThatThrownBy(() -> credited.markWalletCredited(T1)).isInstanceOf(IllegalStateException.class);
        var refunding = in(ProviderStatus.SUCCEEDED, WalletStatus.NOT_CREDITED, RecoveryStatus.REFUND_PENDING);
        assertThatThrownBy(() -> refunding.markWalletCredited(T1)).isInstanceOf(IllegalStateException.class);
        assertThat(refunding.getWalletStatus()).isEqualTo(WalletStatus.NOT_CREDITED);
    }

    @ParameterizedTest @EnumSource(value = WalletStatus.class, names = "CREDITED", mode = EnumSource.Mode.EXCLUDE)
    void markWalletReversedRequiresACredit(WalletStatus from) {
        var a = in(ProviderStatus.SUCCEEDED, from, RecoveryStatus.NONE);
        assertThatThrownBy(() -> a.markWalletReversed(T1)).isInstanceOf(IllegalStateException.class);
        assertThat(a.getWalletStatus()).isEqualTo(from);
    }

    @Test void markWalletReversedAfterCredit() {
        var a = in(ProviderStatus.SUCCEEDED, WalletStatus.CREDITED, RecoveryStatus.NONE);
        a.markWalletReversed(T1);
        assertThat(a.getWalletStatus()).isEqualTo(WalletStatus.REVERSED);
        assertThat(a.getUpdatedAt()).isEqualTo(T1);
    }

    // ------------------------------------------------------------------ recovery status

    /** Recovery is forward-only: verified money-return outcomes are final; a pending refund can only resolve or escalate. */
    static final Set<String> FORBIDDEN_RECOVERY = Set.of(
            "REFUNDED/NONE", "REFUNDED/RECONCILIATION_PENDING", "REFUNDED/REFUND_PENDING", "REFUNDED/REVERSED", "REFUNDED/ESCALATED",
            "REVERSED/NONE", "REVERSED/RECONCILIATION_PENDING", "REVERSED/REFUND_PENDING", "REVERSED/REFUNDED", "REVERSED/ESCALATED",
            "REFUND_PENDING/NONE", "REFUND_PENDING/RECONCILIATION_PENDING",
            // an escalation is cleared only by an authorised resolution (Task 3.9), never by a status write
            "ESCALATED/NONE", "ESCALATED/RECONCILIATION_PENDING");

    static Stream<String> allRecoveryPairs() {
        return Stream.of(RecoveryStatus.values()).flatMap(f -> Stream.of(RecoveryStatus.values()).map(t -> f + "/" + t));
    }

    @ParameterizedTest @MethodSource("allRecoveryPairs")
    void recoveryIsForwardOnly(String pair) {
        var s = pair.split("/");
        RecoveryStatus from = RecoveryStatus.valueOf(s[0]), to = RecoveryStatus.valueOf(s[1]);
        var a = in(ProviderStatus.UNKNOWN, WalletStatus.NOT_CREDITED, from);
        if (FORBIDDEN_RECOVERY.contains(pair)) {
            assertThatThrownBy(() -> a.setRecovery(to, T1)).isInstanceOf(IllegalStateException.class);
            assertThat(a.getRecoveryStatus()).isEqualTo(from);
        } else {
            a.setRecovery(to, T1);
            assertThat(a.getRecoveryStatus()).isEqualTo(to);
        }
    }

    @ParameterizedTest @EnumSource(RecoveryStatus.class)
    void escalateOnlyFromNoneOrReconciliationPending(RecoveryStatus from) {
        var a = in(ProviderStatus.UNKNOWN, WalletStatus.NOT_CREDITED, from);
        a.escalate(T1);
        boolean escalates = from == RecoveryStatus.NONE || from == RecoveryStatus.RECONCILIATION_PENDING;
        assertThat(a.getRecoveryStatus()).isEqualTo(escalates ? RecoveryStatus.ESCALATED : from);
        assertThat(a.getUpdatedAt()).isEqualTo(escalates ? T1 : T0);
    }

    // ------------------------------------------------------------------ initiation outcomes

    @Test void providerReferenceIsBoundOnce() {
        var a = fresh();
        a.bindProviderReference("SIM-AAAA1111");
        a.bindProviderReference("SIM-AAAA1111");                       // idempotent re-bind
        assertThatThrownBy(() -> a.bindProviderReference("SIM-BBBB2222")).isInstanceOf(IllegalStateException.class);
        assertThat(a.getProviderReference()).isEqualTo("SIM-AAAA1111");
    }

    @Test void acceptedSchedulesConfirmationCheckWhileUnresolved() {
        var a = fresh();
        assertThat(a.accepted("SIM-AAAA1111", T0, T1)).isEqualTo(TransitionResult.APPLIED);
        assertThat(a.getInitiationOutcome()).isEqualTo(InitiationOutcome.ACCEPTED);
        assertThat(a.getInitiatedAt()).isEqualTo(T0);
        assertThat(a.getNextCheckAt()).isEqualTo(T1);
    }

    /** A different reference is contradictory provider evidence: escalate, keep the tx alive, never rebind. */
    @Test void acceptedWithDifferentReferenceEscalatesInsteadOfThrowing() {
        var a = fresh();
        a.accepted("SIM-AAAA1111", T0, T1);
        assertThat(a.accepted("SIM-BBBB2222", T2, T2)).isEqualTo(TransitionResult.CONFLICT);
        assertThat(a.getProviderReference()).isEqualTo("SIM-AAAA1111");
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.ESCALATED);
        assertThat(a.getUpdatedAt()).isEqualTo(T2);
    }

    @Test void rejectedFailsTheAttempt() {
        var a = fresh();
        assertThat(a.rejected(T0)).isEqualTo(TransitionResult.APPLIED);
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.FAILED);
        assertThat(a.getInitiationOutcome()).isEqualTo(InitiationOutcome.REJECTED);
        assertThat(a.getProviderVerifiedAt()).isEqualTo(T0);
    }

    /** A late "rejected" for a payment the provider already confirmed contradicts verified evidence: escalate. */
    @Test void rejectedAfterSuccessEscalatesAndKeepsEvidence() {
        var a = fresh();
        a.accepted("SIM-AAAA1111", T0, T1);
        a.applyProviderStatus(ProviderStatus.SUCCEEDED, T1);
        assertThat(a.rejected(T2)).isEqualTo(TransitionResult.CONFLICT);
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.SUCCEEDED);
        assertThat(a.getInitiationOutcome()).isEqualTo(InitiationOutcome.ACCEPTED);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.ESCALATED);
        assertThat(a.getUpdatedAt()).isEqualTo(T2);
    }

    @Test void indeterminateMovesToUnknownAndPendingReconciliation() {
        var a = fresh();
        a.indeterminate(T0, T1);
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.UNKNOWN);
        assertThat(a.getInitiationOutcome()).isEqualTo(InitiationOutcome.INDETERMINATE);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.RECONCILIATION_PENDING);
        assertThat(a.getNextCheckAt()).isEqualTo(T1);
    }

    /** A timeout answer processed after the webhook already verified the payment must not reopen or rewrite it. */
    @Test void lateIndeterminateNeverReopensVerifiedOrEscalatedAttempt() {
        var a = fresh();
        a.accepted("SIM-AAAA1111", T0, T1);
        a.applyProviderStatus(ProviderStatus.SUCCEEDED, T0);
        a.markWalletCredited(T0);
        a.escalate(T0);
        a.indeterminate(T1, T2);
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.SUCCEEDED);
        assertThat(a.getInitiationOutcome()).isEqualTo(InitiationOutcome.ACCEPTED);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.ESCALATED);
        assertThat(a.getNextCheckAt()).isNull();
        assertThat(a.getUpdatedAt()).isEqualTo(T0);
    }
    /** A late timeout answer after the provider already accepted (PENDING) neither rewrites the outcome nor reopens reconciliation. */
    @Test void lateIndeterminateAfterAcceptedPendingChangesNothing() {
        var a = fresh();
        a.accepted("SIM-AAAA1111", T0, T2);
        a.applyProviderStatus(ProviderStatus.PENDING, T0);
        a.indeterminate(T1, T1.plusSeconds(5));
        assertThat(a.getProviderStatus()).isEqualTo(ProviderStatus.PENDING);
        assertThat(a.getInitiationOutcome()).isEqualTo(InitiationOutcome.ACCEPTED);
        assertThat(a.getRecoveryStatus()).isEqualTo(RecoveryStatus.NONE);
        assertThat(a.getNextCheckAt()).isEqualTo(T2);
    }

    // ------------------------------------------------------------------ re-send claim (lease on next_check_at)

    static final Duration GRACE = Duration.ofSeconds(10);

    @Test void resendIsClaimedOnlyAfterTheGraceAndThenLeased() {
        var a = fresh();                                                     // created T0, never sent
        assertThat(a.claimResend(T0.plusSeconds(9), GRACE)).isFalse();
        assertThat(a.claimResend(T0.plusSeconds(10), GRACE)).isTrue();
        assertThat(a.getNextCheckAt()).isEqualTo(T0.plusSeconds(20));
        assertThat(a.claimResend(T0.plusSeconds(11), GRACE)).as("lease held by the first claimant").isFalse();
        assertThat(a.claimResend(T0.plusSeconds(20), GRACE)).as("lease expired").isTrue();
    }

    @Test void resendGraceCountsFromTheFirstSend() {
        var a = fresh();
        a.indeterminate(T0.plusSeconds(30), T0.plusSeconds(30));
        assertThat(a.claimResend(T0.plusSeconds(39), GRACE)).isFalse();
        assertThat(a.claimResend(T0.plusSeconds(40), GRACE)).isTrue();
    }

    @Test void confirmedOrEscalatedAttemptsAreNeverResent() {
        var pending = fresh(); pending.applyProviderStatus(ProviderStatus.PENDING, T0);
        var failed = fresh(); failed.rejected(T0);
        var escalated = fresh(); escalated.indeterminate(T0, T0); escalated.escalate(T0);
        var later = T0.plus(Duration.ofMinutes(5));
        assertThat(pending.claimResend(later, GRACE)).isFalse();
        assertThat(failed.claimResend(later, GRACE)).isFalse();
        assertThat(escalated.claimResend(later, GRACE)).isFalse();
        assertThat(escalated.getNextCheckAt()).isEqualTo(T0);
    }
}
