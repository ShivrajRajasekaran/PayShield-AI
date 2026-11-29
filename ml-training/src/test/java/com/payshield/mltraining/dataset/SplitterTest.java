package com.payshield.mltraining.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SplitterTest {
    static final DatasetGenerator.Config CFG = DatasetGenerator.Config.defaults(42);
    static final Duration PURGE = Duration.ofHours(1);
    static List<Example> data;
    static Splits s;

    @BeforeAll static void split() {
        data = new DatasetGenerator().generate(CFG);
        s = Splitter.split(data, CFG.start(), Duration.ofDays(9), Duration.ofDays(2), PURGE);
    }

    @Test void timeOrderedWithAPurgedGapAtEachBoundary() {
        assertThat(Duration.between(s.train().getLast().initiatedAt(), s.validation().getFirst().initiatedAt())).isGreaterThanOrEqualTo(PURGE.multipliedBy(2));
        assertThat(Duration.between(s.validation().getLast().initiatedAt(), s.test().getFirst().initiatedAt())).isGreaterThanOrEqualTo(PURGE.multipliedBy(2));
        assertThat(s.train().size()).isGreaterThan(s.test().size()).isGreaterThan(0);
        assertThat(s.test().size()).isGreaterThan(s.validation().size()).isGreaterThan(0);
    }

    /** One incident never feeds two splits: no episode id appears in more than one of them. */
    @Test void incidentEpisodesAreDisjointAcrossSplits() {
        Set<Long> tr = episodes(s.train()), va = episodes(s.validation()), te = episodes(s.test());
        assertThat(tr).isNotEmpty().doesNotContainAnyElementsOf(va).doesNotContainAnyElementsOf(te);
        assertThat(va).isNotEmpty().doesNotContainAnyElementsOf(te);
        assertThat(te).isNotEmpty();
    }

    @Test void everyExampleIsAccountedFor() {
        assertThat(s.train().size() + s.validation().size() + s.test().size() + s.droppedInPurge() + s.droppedSpanningEpisode()).isEqualTo(data.size());
        assertThat(s.droppedInPurge()).isPositive();
    }

    /** The purge must outlast the longest feature look-back, or a split's first features would summarise the previous split's labels. */
    @Test void refusesAPurgeShorterThanTheFeatureLookBack() {
        assertThatIllegalArgumentException().isThrownBy(() -> Splitter.split(data, CFG.start(), Duration.ofDays(9), Duration.ofDays(2), Duration.ofMinutes(10)))
            .withMessageContaining("purge");
    }

    static Set<Long> episodes(List<Example> xs) { return xs.stream().flatMap(e -> e.activeEpisodes().stream()).collect(Collectors.toSet()); }
}
