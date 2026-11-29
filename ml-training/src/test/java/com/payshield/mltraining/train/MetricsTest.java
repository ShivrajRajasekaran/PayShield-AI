package com.payshield.mltraining.train;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class MetricsTest {
    @Test void perfectRankingHasPrAucOne() {
        var r = Metrics.report(new double[]{0.9, 0.8, 0.2, 0.1}, new boolean[]{true, true, false, false}, 0.5);
        assertThat(r.prAuc()).isCloseTo(1.0, within(1e-9));
        assertThat(r.precision()).isEqualTo(1.0);
        assertThat(r.recall()).isEqualTo(1.0);
        assertThat(r.brier()).isCloseTo((0.01 + 0.04 + 0.04 + 0.01) / 4, within(1e-9));
        assertThat(r.prevalence()).isEqualTo(0.5);
    }

    @Test void noWarningsMeansPrecisionNaNNotOne() {
        var r = Metrics.report(new double[]{0.1, 0.2}, new boolean[]{true, false}, 0.5);
        assertThat(r.recall()).isZero();
        assertThat(r.precision()).isNaN();
    }

    @Test void averagePrecisionOfAWorstRankingEqualsPositiveShareAtTheTail() {
        var r = Metrics.report(new double[]{0.9, 0.8, 0.1}, new boolean[]{false, false, true}, 0.5);
        assertThat(r.prAuc()).isCloseTo(1.0 / 3, within(1e-9));
        assertThat(r.falseWarnings()).isEqualTo(2);
        assertThat(r.missedIncidents()).isEqualTo(1);
    }

    /** 6 rows: warned {0.9 delayed, 0.8 on time, 0.7 delayed}; quiet {0.3 delayed, 0.2 on time, 0.1 on time}. */
    @Test void confusionMatrixF1AndFalsePositiveRate() {
        var r = Metrics.report(new double[]{0.9, 0.8, 0.7, 0.3, 0.2, 0.1}, new boolean[]{true, false, true, true, false, false}, 0.5);
        assertThat(new long[]{r.truePositives(), r.falsePositives(), r.falseNegatives(), r.trueNegatives()}).containsExactly(2, 1, 1, 2);
        assertThat(r.f1()).isCloseTo(2 * (2 / 3.0) * (2 / 3.0) / (4 / 3.0), within(1e-9));   // P = R = 2/3
        assertThat(r.falsePositiveRate()).isCloseTo(1 / 3.0, within(1e-9));               // 1 of 3 on-time payments warned
    }

    @Test void f1IsNaNWhenNothingIsWarned() {
        assertThat(Metrics.report(new double[]{0.1, 0.2}, new boolean[]{true, false}, 0.5).f1()).isNaN();
    }

    @Test void calibrationBinsCompareMeanPredictionWithObservedRate() {
        var bins = Metrics.calibration(new double[]{0.05, 0.05, 0.6, 0.8, 1.0}, new boolean[]{false, false, true, false, true},
                                       new double[]{0, 0.1, 0.5, 1.0});
        assertThat(bins).hasSize(2);                                                       // [0.1, 0.5) is empty: omitted
        assertThat(bins.get(0)).isEqualTo(new Metrics.CalibrationBin(0, 0.1, 2, 0.05, 0.0));
        assertThat(bins.get(1).count()).isEqualTo(3);                                      // 1.0 lands in the last, closed bin
        assertThat(bins.get(1).meanPredicted()).isCloseTo(0.8, within(1e-9));
        assertThat(bins.get(1).observedRate()).isCloseTo(2 / 3.0, within(1e-9));
    }

    @Test void percentilesUseNearestRank() {
        assertThat(Metrics.percentile(new long[]{5, 1, 4, 2, 3}, 0.5)).isEqualTo(3);
        assertThat(Metrics.percentile(new long[]{5, 1, 4, 2, 3}, 0.95)).isEqualTo(5);
    }
}
