package com.payshield.simulator.chaos.runtime;

import com.payshield.simulator.chaos.Conditions;
import java.time.Instant;

/** Conditions in effect at a wall-clock instant. Only the chaos profile's source is {@link #live()}. */
@FunctionalInterface
public interface ConditionsSource {
    Conditions at(Instant t);

    /**
     * False outside the chaos profile: the simulator then stays fully deterministic (instant probes, magic amounts only),
     * even though {@link Conditions#HEALTHY} carries small baseline failure rates.
     */
    default boolean live() { return false; }
}
