package com.jinjin.memory.domain;

import java.time.Instant;

/**
 * Watermark and execution metadata for LSM-style background associative consolidation.
 */
public record CompactionState(
        Instant lastProcessedLearnedAt,
        Instant lastCompactedAt,
        Instant lastMajorAt,
        long runsCount
) {
    public static CompactionState empty() {
        return new CompactionState(null, null, null, 0L);
    }
}
