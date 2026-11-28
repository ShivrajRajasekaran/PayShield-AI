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

    @Test void percentilesUseNearestRank() {
        assertThat(Metrics.percentile(new long[]{5, 1, 4, 2, 3}, 0.5)).isEqualTo(3);
        assertThat(Metrics.percentile(new long[]{5, 1, 4, 2, 3}, 0.95)).isEqualTo(5);
    }
}
