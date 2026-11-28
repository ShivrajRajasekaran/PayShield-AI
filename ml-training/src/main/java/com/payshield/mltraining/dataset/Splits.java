package com.payshield.mltraining.dataset;

import java.util.List;

/**
 * @param droppedInPurge         examples within the purge gap of a split boundary
 * @param droppedSpanningEpisode examples during an incident first observed in an earlier split
 */
public record Splits(List<Example> train, List<Example> validation, List<Example> test, int droppedInPurge, int droppedSpanningEpisode) {}
