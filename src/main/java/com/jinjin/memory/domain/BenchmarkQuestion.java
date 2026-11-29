package com.jinjin.memory.domain;

import java.time.Instant;
import java.util.List;

public record BenchmarkQuestion(
        String id,
        String category,
        String query,
        String expectedTopicKey,
        List<String> expectedEventIds,
        String expectedAnswer,
        Instant expectedOccurredAt,
        Instant expectedLearnedAt
) {
}
