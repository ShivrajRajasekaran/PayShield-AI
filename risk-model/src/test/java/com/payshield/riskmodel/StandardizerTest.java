package com.payshield.riskmodel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;
import org.junit.jupiter.api.Test;

class StandardizerTest {
    @Test void fitsZeroMeanUnitVarianceAndGuardsConstantColumns() {
        var s = Standardizer.fit(List.of(new double[]{1, 5}, new double[]{3, 5}));
        assertThat(s.apply(new double[]{2, 5})).containsExactly(0.0, 0.0);
        assertThat(s.apply(new double[]{3, 5})[0]).isCloseTo(1.0, within(1e-9));
        assertThat(s.stds()[1]).isEqualTo(1.0);
    }
}
