package com.payshield.payment.state;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class ProviderStatusTransitionsTest {
    @ParameterizedTest(name = "{0} -> {1} = {2}")
    @CsvSource({
        "NOT_STARTED, INITIATED, APPLIED", "NOT_STARTED, UNKNOWN, APPLIED", "INITIATED, PENDING, APPLIED",
        "UNKNOWN, PENDING, APPLIED", "PENDING, SUCCEEDED, APPLIED", "UNKNOWN, FAILED, APPLIED",
        "PENDING, UNKNOWN, REJECTED_REGRESSION", "SUCCEEDED, PENDING, REJECTED_REGRESSION",
        "SUCCEEDED, UNKNOWN, REJECTED_REGRESSION", "FAILED, PENDING, REJECTED_REGRESSION",
        "SUCCEEDED, FAILED, CONFLICT", "FAILED, SUCCEEDED, CONFLICT",
        "SUCCEEDED, SUCCEEDED, NO_OP", "PENDING, PENDING, NO_OP", "PENDING, NOT_STARTED, REJECTED_REGRESSION",
        "UNKNOWN, INITIATED, REJECTED_REGRESSION", "INITIATED, UNKNOWN, APPLIED",
        "NOT_STARTED, SUCCEEDED, APPLIED" // webhook lands before the initiation response
    })
    void evaluatesMonotonically(ProviderStatus from, ProviderStatus to, TransitionResult expected) {
        assertThat(ProviderStatusTransitions.evaluate(from, to)).isEqualTo(expected);
    }

    @ParameterizedTest
    @EnumSource(value = ProviderStatus.class, names = {"SUCCEEDED", "FAILED"})
    void terminalStatusIsNeverLeft(ProviderStatus terminal) {
        for (ProviderStatus to : ProviderStatus.values()) {
            assertThat(ProviderStatusTransitions.evaluate(terminal, to)).as("%s -> %s", terminal, to)
                    .isNotEqualTo(TransitionResult.APPLIED);
        }
    }
}
