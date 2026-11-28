package com.payshield.riskmodel.calibration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class PlattCalibratorTest {
    @Test void correctsOverconfidentScores() {
        var rnd = new SplittableRandom(7);
        int n = 20_000; double[] raw = new double[n]; boolean[] y = new boolean[n];
        for (int i = 0; i < n; i++) {
            double trueP = rnd.nextDouble();
            y[i] = rnd.nextDouble() < trueP;
            raw[i] = Math.pow(trueP, 0.3);                     // systematically over-confident
        }
        var cal = PlattCalibrator.fit(raw, y);
        assertThat(cal.apply(Math.pow(0.2, 0.3))).isCloseTo(0.2, within(0.07));
        assertThat(cal.apply(Math.pow(0.8, 0.3))).isCloseTo(0.8, within(0.07));
    }

    @Test void monotonicAndBounded() {
        var cal = new PlattCalibrator(1.3, -0.4);
        assertThat(cal.apply(0.2)).isLessThan(cal.apply(0.6));
        assertThat(cal.apply(0.0)).isBetween(0.0, 1.0);
        assertThat(cal.apply(1.0)).isBetween(0.0, 1.0);
    }
}
