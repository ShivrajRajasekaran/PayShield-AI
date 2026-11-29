package com.payshield.simulator.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChaosScheduleTest {
    static final Instant T0 = Instant.parse("2026-01-05T00:00:00Z");

    @Test void sameSeedSameScheduleAndAnotherSeedDiffers() {
        var a = ChaosSchedule.generate(42, T0, Duration.ofDays(2), ChaosConfig.defaults());
        assertThat(ChaosSchedule.generate(42, T0, Duration.ofDays(2), ChaosConfig.defaults()).episodes()).isEqualTo(a.episodes());
        assertThat(ChaosSchedule.generate(43, T0, Duration.ofDays(2), ChaosConfig.defaults()).episodes()).isNotEqualTo(a.episodes());
    }

    /** Prefix-stable: extending the horizon never changes episodes already scheduled (dataset prefix invariance relies on it). */
    @Test void aLongerHorizonOnlyAppendsEpisodes() {
        var shorter = ChaosSchedule.generate(42, T0, Duration.ofDays(2), ChaosConfig.defaults()).episodes();
        var longer = ChaosSchedule.generate(42, T0, Duration.ofDays(3), ChaosConfig.defaults()).episodes();
        assertThat(longer).containsAll(shorter);
        assertThat(longer.stream().filter(e -> e.start().isBefore(T0.plus(Duration.ofDays(2)))).toList()).isEqualTo(shorter);
    }

    @Test void coversEveryTypeWithVariedSeverityAndDurationAndOverlaps() {
        var s = ChaosSchedule.generate(42, T0, Duration.ofDays(14), ChaosConfig.defaults());
        assertThat(s.episodes()).extracting(Episode::type).contains(EpisodeType.values());
        assertThat(s.episodes()).allSatisfy(e -> {
            assertThat(e.severity()).isBetween(0.2, 1.0);
            assertThat(e.duration()).isBetween(Duration.ofMinutes(2), Duration.ofMinutes(45));
        });
        assertThat(s.episodes()).anyMatch(e -> s.at(e.start().plusSeconds(1)).activeEpisodeIds().size() > 1);
        assertThat(s.episodes()).isSortedAccordingTo((x, y) -> x.start().compareTo(y.start()));
    }

    @Test void conditionsAreHealthyOutsideEpisodesAndDegradedInsideOnlyWhileActive() {
        var s = ChaosSchedule.generate(42, T0, Duration.ofDays(14), ChaosConfig.defaults());
        assertThat(s.at(T0.minusSeconds(1))).isEqualTo(Conditions.HEALTHY);
        var latency = s.episodes().stream().filter(e -> e.type() == EpisodeType.MERCHANT_LATENCY).findFirst().orElseThrow();
        var during = s.at(latency.start().plusSeconds(1));
        assertThat(during.merchantLatencyFactor()).isGreaterThan(1.0);
        assertThat(during.activeEpisodeIds()).contains(latency.id());
        assertThat(s.at(latency.end()).activeEpisodeIds()).doesNotContain(latency.id());       // end is exclusive
    }

    @Test void eachEpisodeTypeDegradesItsOwnSignal() {
        var at = T0.plusSeconds(60);
        for (var type : EpisodeType.values()) {
            var c = ChaosSchedule.of(List.of(new Episode(1, type, T0, Duration.ofMinutes(5), 1.0)), Duration.ofMinutes(5)).at(at);
            var h = Conditions.HEALTHY;
            switch (type) {
                case MERCHANT_LATENCY -> assertThat(c.merchantLatencyFactor()).isEqualTo(10);
                case MERCHANT_ERRORS -> assertThat(c.merchantErrorRate()).isEqualTo(0.6);
                case PROVIDER_LATENCY -> assertThat(c.providerLatencyFactor()).isEqualTo(10);
                case PROVIDER_TIMEOUT_BURST -> assertThat(c.providerTimeoutRate()).isEqualTo(0.5);
                case CALLBACK_LOSS -> assertThat(c.callbackLossRate()).isEqualTo(0.7);
                case CLIENT_NETWORK -> { assertThat(c.clientRttFactor()).isEqualTo(15); assertThat(c.clientErrorRate()).isEqualTo(0.4); }
            }
            assertThat(c.degraded()).isTrue();
            assertThat(h.degraded()).isFalse();
        }
    }

    /** Injected episodes can be longer than the generator's maximum; at() must still see them. */
    @Test void longInjectedEpisodesAreSeenWhenTheScheduleIsBuiltWithTheirMaximum() {
        var long6h = new Episode(-1, EpisodeType.PROVIDER_LATENCY, T0, Duration.ofHours(6), 0.5);
        assertThat(ChaosSchedule.of(List.of(long6h), Duration.ofHours(6)).at(T0.plus(Duration.ofHours(5))).degraded()).isTrue();
    }
}
