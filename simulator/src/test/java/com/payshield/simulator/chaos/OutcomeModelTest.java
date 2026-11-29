package com.payshield.simulator.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.SplittableRandom;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Labels must not be a deterministic function of conditions (spec §11): both edge cases must occur. */
class OutcomeModelTest {
    final OutcomeModel model = new OutcomeModel(ChaosConfig.defaults());
    static final Duration DEADLINE = Duration.ofSeconds(60);

    static boolean delayed(OutcomeModel.Outcome o) { return o.confirmationDelay() == null || o.confirmationDelay().compareTo(DEADLINE) > 0; }

    long delayedOf(Conditions c, int n, long seed) {
        var rnd = new SplittableRandom(seed);
        return IntStream.range(0, n).mapToObj(i -> model.sample(c, rnd)).filter(OutcomeModelTest::delayed).count();
    }

    @Test void healthyConditionsMostlyConfirmButSometimesDoNot() {
        assertThat(delayedOf(Conditions.HEALTHY, 20_000, 1)).isBetween(20L, 400L);      // "healthy, then an unexpected failure"
    }

    @Test void degradedConditionsOftenDelayButSometimesStillSucceed() {
        var bad = new Conditions(1, 0.3, 6, 0.4, 0.5, 1, 0.01, List.of(1L));
        assertThat(delayedOf(bad, 5_000, 2)).isBetween(1_500L, 4_800L);                // "unstable, yet the payment is fine"
    }

    @Test void sameGeneratorStateSameOutcome() {
        var bad = new Conditions(1, 0.3, 6, 0.4, 0.5, 1, 0.01, List.of(1L));
        assertThat(model.sample(bad, new SplittableRandom(9))).isEqualTo(model.sample(bad, new SplittableRandom(9)));
    }

    @Test void lostCallbacksAndProviderTimeoutsAreReportedSeparatelyFromTheDelay() {
        var rnd = new SplittableRandom(3);
        var lossy = new Conditions(1, 0.002, 1, 0.002, 1.0, 1, 0.01, List.of(1L));
        var o = IntStream.range(0, 100).mapToObj(i -> model.sample(lossy, rnd)).filter(x -> x.confirmationDelay() != null).findFirst().orElseThrow();
        assertThat(o.callbackLost()).isTrue();
        assertThat(o.confirmationDelay()).as("only reconciliation polling finds it").isGreaterThanOrEqualTo(DEADLINE);
    }
}
