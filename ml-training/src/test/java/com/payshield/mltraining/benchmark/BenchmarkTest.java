package com.payshield.mltraining.benchmark;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.mltraining.benchmark.Benchmark.Row;
import com.payshield.mltraining.benchmark.Benchmark.Scored;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class BenchmarkTest {
    /** 2 000 attempts, ~10 % incidents; the rule index and the model probability both carry some signal. */
    static Scored synthetic(long seed) {
        var rnd = new SplittableRandom(seed);
        int n = 2_000;
        boolean[] y = new boolean[n]; int[] rules = new int[n]; double[] model = new double[n];
        for (int i = 0; i < n; i++) {
            y[i] = rnd.nextDouble() < 0.10;
            rules[i] = (int) Math.min(100, Math.max(0, (y[i] ? 35 : 20) + rnd.nextGaussian() * 15));
            model[i] = Math.min(1, Math.max(0, (y[i] ? 0.35 : 0.08) + rnd.nextGaussian() * 0.12));
        }
        return new Scored(y, rules, model);
    }

    final Benchmark.Result result = Benchmark.compare(synthetic(1), synthetic(2), 30, 42);

    Row row(String arm, double deferral) {
        return result.rows().stream().filter(r -> r.arm().equals(arm) && r.deferralRate() == deferral).findFirst().orElseThrow();
    }

    @Test void everyArmIsRunOnTheSameAttemptsUnderBothDeferralAssumptions() {
        assertThat(result.rows()).extracting(Row::arm).containsOnly("A", "B", "C", "C=");
        assertThat(result.rows()).hasSize(8);
        assertThat(result.rows()).extracting(Row::n).containsOnly(2_000);
        assertThat(result.rows()).extracting(Row::incidents).containsOnly(row("A", 1.0).incidents());
    }

    @Test void accountingIsExhaustiveAndADeferredAttemptIsNeverASuccess() {
        for (Row r : result.rows()) {
            assertThat(r.deferred() + r.completed()).as(r.arm()).isEqualTo(r.n());
            assertThat(r.completedOnTime() + r.completedDelayed()).isEqualTo(r.completed());
            assertThat(r.warnedIncidents() + r.falseWarnings()).isEqualTo(r.warned());
            assertThat(r.deferredIncidents() + r.deferredNonIncidents()).isEqualTo(r.deferred());
            assertThat(r.missedIncidents() + r.warnedIncidents()).isEqualTo(r.incidents());
            // completed-and-delayed = incidents nobody warned about + warned incidents the customer paid anyway
            assertThat(r.completedDelayed()).isEqualTo(r.missedIncidents() + r.warnedIncidents() - r.deferredIncidents());
            assertThat(r.completedOnTime()).isLessThanOrEqualTo(r.completed());          // successes come only from completions
        }
    }

    @Test void noWarningMeansNothingDeferredAndEveryIncidentMissed() {
        for (double d : new double[] {1.0, 0.5}) {
            var a = row("A", d);
            assertThat(a.warned()).isZero();
            assertThat(a.deferred()).isZero();
            assertThat(a.missedIncidents()).isEqualTo(a.incidents());
            assertThat(a.falseWarnings()).isZero();
            assertThat(a.precision()).isNaN();                                             // never a flattering 1.0
        }
    }

    @Test void fullDeferralDefersExactlyTheWarnedAttempts() {
        for (String arm : new String[] {"B", "C", "C="}) assertThat(row(arm, 1.0).deferred()).isEqualTo(row(arm, 1.0).warned());
    }

    /** Deferral is decided by a seeded draw per attempt, never by its label: flipping every label leaves it unchanged. */
    @Test void deferralNeverLooksAtTheLabel() {
        var s = synthetic(1);
        boolean[] flipped = s.incident().clone();
        for (int i = 0; i < flipped.length; i++) flipped[i] = !flipped[i];
        var original = Benchmark.compare(s, synthetic(2), 30, 42);
        var relabelled = Benchmark.compare(new Scored(flipped, s.rulesIndex(), s.modelProbability()), synthetic(2), 30, 42);
        for (int i = 0; i < original.rows().size(); i++)
            assertThat(relabelled.rows().get(i).deferred()).isEqualTo(original.rows().get(i).deferred());
    }

    @Test void halfDeferralIsReproducibleAndRoughlyHalf() {
        var again = Benchmark.compare(synthetic(1), synthetic(2), 30, 42);
        assertThat(again.rows()).isEqualTo(result.rows());
        var b = row("B", 0.5);
        assertThat(b.deferred()).isBetween((int) (b.warned() * 0.4), (int) (b.warned() * 0.6));
    }

    /** "Compare at equal recall" (§18): C='s cut-off is chosen on VALIDATION to match B's validation recall. */
    @Test void theEqualRecallCutOffIsChosenOnValidationOnly() {
        assertThat(result.modelValidationRecall()).isGreaterThanOrEqualTo(result.rulesValidationRecall());
        var testOnlyChange = Benchmark.compare(synthetic(9), synthetic(2), 30, 42);         // different TEST data
        assertThat(testOnlyChange.equalRecallCutoff()).isEqualTo(result.equalRecallCutoff());
        assertThat(row("C=", 1.0).cutoff()).isEqualTo(result.equalRecallCutoff());
    }

    @Test void onlyTheCalibratedModelGetsABrierScore() {
        assertThat(row("C", 1.0).brier()).isBetween(0.0, 1.0);
        assertThat(row("B", 1.0).brier()).isNaN();
        assertThat(row("A", 1.0).prAuc()).isNaN();
    }
}
