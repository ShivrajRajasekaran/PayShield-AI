package com.payshield.mltraining.dataset;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Time-ordered train / validation / test, grouped by incident (spec §11).
 * <ul>
 *   <li>Examples within {@code purge} of a boundary are dropped. The purge must outlast {@link DatasetGenerator#MAX_LOOKBACK},
 *       so the first features of a split never summarise labels that belong to the previous split.</li>
 *   <li>An incident belongs to the split where it is first observed; examples from it in a later split are dropped,
 *       so one incident never feeds two splits.</li>
 * </ul>
 */
public final class Splitter {
    private Splitter() {}

    /** @param data time-ordered, as produced by {@link DatasetGenerator} */
    public static Splits split(List<Example> data, Instant start, Duration train, Duration validation, Duration purge) {
        if (purge.compareTo(DatasetGenerator.MAX_LOOKBACK) < 0)
            throw new IllegalArgumentException("purge " + purge + " is shorter than the feature look-back " + DatasetGenerator.MAX_LOOKBACK);
        Instant valStart = start.plus(train), testStart = valStart.plus(validation);
        Map<Long, Integer> incidentSplit = new HashMap<>();
        for (var e : data) for (long id : e.activeEpisodes()) incidentSplit.putIfAbsent(id, segment(e.initiatedAt(), valStart, testStart));

        List<List<Example>> out = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        int purged = 0, spanning = 0;
        for (var e : data) {
            Instant t = e.initiatedAt();
            if (near(t, valStart, purge) || near(t, testStart, purge)) { purged++; continue; }
            int seg = segment(t, valStart, testStart);
            if (e.activeEpisodes().stream().anyMatch(id -> incidentSplit.get(id) != seg)) { spanning++; continue; }
            out.get(seg).add(e);
        }
        return new Splits(List.copyOf(out.get(0)), List.copyOf(out.get(1)), List.copyOf(out.get(2)), purged, spanning);
    }

    private static int segment(Instant t, Instant valStart, Instant testStart) { return t.isBefore(valStart) ? 0 : t.isBefore(testStart) ? 1 : 2; }
    private static boolean near(Instant t, Instant boundary, Duration gap) { return Duration.between(t, boundary).abs().compareTo(gap) < 0; }
}
