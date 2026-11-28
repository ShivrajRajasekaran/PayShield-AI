package com.payshield.mltraining.dataset;

import com.payshield.riskmodel.PaymentFeatures;
import java.time.Instant;
import java.util.List;

/**
 * One payment, as seen at initiation.
 *
 * @param delayed        the LABEL (no verified confirmation within the deadline); never an encoder input
 * @param activeEpisodes ground-truth incident ids at initiation: used ONLY to group splits, never as a feature
 * @param degraded       ground truth (any episode active): for reporting only, never a feature
 */
public record Example(Instant initiatedAt, PaymentFeatures features, boolean delayed, List<Long> activeEpisodes, boolean degraded) {
    public Example { activeEpisodes = List.copyOf(activeEpisodes); }
}
