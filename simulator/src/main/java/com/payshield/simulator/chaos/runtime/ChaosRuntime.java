package com.payshield.simulator.chaos.runtime;

import com.payshield.simulator.chaos.ChaosConfig;
import com.payshield.simulator.chaos.ChaosSchedule;
import com.payshield.simulator.chaos.Conditions;
import com.payshield.simulator.config.SimProperties;
import java.time.Clock;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
class ChaosRuntime {
    @Bean @Profile("!chaos")
    ConditionsSource healthy() { return t -> Conditions.HEALTHY; }

    /** Seeded from sim.seed and anchored at boot, so a given seed replays the same incident timeline relative to startup. */
    @Bean @Profile("chaos")
    LiveChaos chaos(SimProperties props, Clock clock) {
        var cfg = ChaosConfig.defaults();
        var schedule = ChaosSchedule.generate(props.seed(), clock.instant(), props.chaosHorizon(), cfg);
        LoggerFactory.getLogger(ChaosRuntime.class).info("chaos profile active seed={} horizon={} seededEpisodes={}",
            props.seed(), props.chaosHorizon(), schedule.episodes().size());
        return new LiveChaos(schedule, cfg.maxDuration(), clock);
    }
}
