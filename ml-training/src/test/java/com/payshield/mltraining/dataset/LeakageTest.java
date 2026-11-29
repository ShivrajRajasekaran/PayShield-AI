package com.payshield.mltraining.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.simulator.chaos.OutcomeModel;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Spec §11: features at initiation may use only information the merchant could observe at that moment. */
class LeakageTest {
    static final DatasetGenerator.Config CFG = DatasetGenerator.Config.defaults(42).withHorizon(Duration.ofDays(1));

    /**
     * Flip ONE payment's label (confirmed → never confirmed; its timeout/callback facts untouched). Nothing observable
     * before that payment's deadline may change — not its own features, not any earlier or concurrent payment's.
     */
    @Test void aLabelInfluencesNoFeatureBeforeItsDeadlineHasPassed() {
        var base = new DatasetGenerator().generate(CFG);
        int k = IntStream.range(base.size() / 2, base.size()).filter(i -> !base.get(i).delayed()).findFirst().orElseThrow();
        var flipped = new DatasetGenerator().generate(CFG, (i, o) -> i == k ? new OutcomeModel.Outcome(null, o.callbackLost(), o.providerTimedOut()) : o);

        assertThat(flipped).hasSameSizeAs(base);
        assertThat(flipped.get(k).delayed()).isTrue();
        Instant knowable = base.get(k).initiatedAt().plus(DatasetGenerator.DEADLINE);
        for (int i = 0; i < base.size(); i++) {
            var e = base.get(i);
            if (e.initiatedAt().isAfter(knowable)) break;
            assertThat(flipped.get(i).features()).as("example %d at %s", i, e.initiatedAt()).isEqualTo(e.features());
        }
        // sanity: the flip IS visible once the deadline has passed (else this test would prove nothing)
        assertThat(IntStream.range(k + 1, base.size()).filter(i -> base.get(i).initiatedAt().isAfter(knowable))
            .anyMatch(i -> !flipped.get(i).features().equals(base.get(i).features()))).isTrue();
    }

    /** Extending the simulation into the future must not change a single earlier example. */
    @Test void examplesNeverDependOnTheFuture() {
        var oneDay = new DatasetGenerator().generate(CFG);
        var twoDays = new DatasetGenerator().generate(CFG.withHorizon(Duration.ofDays(2)));
        assertThat(twoDays.subList(0, oneDay.size())).isEqualTo(oneDay);
        assertThat(twoDays.get(oneDay.size()).initiatedAt()).isAfterOrEqualTo(CFG.start().plus(CFG.horizon()));
    }

    /** The encoder input is the PaymentFeatures record; the label must not be one of its components. */
    @Test void theLabelIsNotAFeature() {
        List<String> components = java.util.Arrays.stream(com.payshield.riskmodel.PaymentFeatures.class.getRecordComponents()).map(c -> c.getName()).toList();
        assertThat(components).noneMatch(n -> n.toLowerCase().contains("delay") && !n.equals("providerConfirmationDelayRate15m"))
            .doesNotContain("delayed", "confirmationDelayed", "degraded", "activeEpisodes");
    }
}
