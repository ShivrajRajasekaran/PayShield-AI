package com.payshield.simulator.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ScenarioTest {
    @ParameterizedTest
    @CsvSource({
        "50000, HEALTHY", "50001, CALLBACK_LOST", "50002, CALLBACK_DUPLICATE", "50003, CALLBACK_OUT_OF_ORDER",
        "50004, PENDING_LONG", "50005, TIMEOUT_AFTER_ACCEPT", "50006, TIMEOUT_BEFORE_ACCEPT", "50007, FINAL_FAILURE",
        "50008, SUCCESS_THEN_REVERSAL", "50009, REFUND_AFTER_SUCCESS", "50010, AMOUNT_MISMATCH", "50011, BAD_SIGNATURE",
        "50012, HEALTHY", "50099, HEALTHY", "1, CALLBACK_LOST", "100, HEALTHY"
    })
    void paisePartSelectsScenario(long amountPaise, Scenario expected) {
        assertThat(Scenario.fromAmount(amountPaise)).isEqualTo(expected);
    }
}
