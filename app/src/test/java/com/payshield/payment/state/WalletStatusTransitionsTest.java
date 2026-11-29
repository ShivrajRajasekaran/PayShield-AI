package com.payshield.payment.state;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class WalletStatusTransitionsTest {
    /** The whole table: a credit only ever moves forward (retry → credited → reversed); everything else is refused. */
    static final Set<String> ALLOWED = Set.of(
        "NOT_CREDITED/CREDITED", "NOT_CREDITED/CREDIT_EXCEPTION",
        "CREDIT_EXCEPTION/CREDITED", "CREDIT_EXCEPTION/CREDIT_EXCEPTION",
        "CREDITED/REVERSED");

    @Test void truthTable() {
        for (WalletStatus from : WalletStatus.values())
            for (WalletStatus to : WalletStatus.values())
                assertThat(WalletStatusTransitions.allowed(from, to)).as(from + "/" + to).isEqualTo(ALLOWED.contains(from + "/" + to));
    }

    @Test void neverBackToUncredited() {
        for (WalletStatus from : WalletStatus.values()) assertThat(WalletStatusTransitions.allowed(from, WalletStatus.NOT_CREDITED)).isFalse();
    }
}
