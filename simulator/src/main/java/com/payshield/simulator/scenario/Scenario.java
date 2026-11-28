package com.payshield.simulator.scenario;

/** D4 magic amounts: the paise part selects the scenario. Extended in Task 2.1. */
public enum Scenario {
    HEALTHY;
    public static Scenario fromAmount(long amountPaise) { return HEALTHY; }
}
