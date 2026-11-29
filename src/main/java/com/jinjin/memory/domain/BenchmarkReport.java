package com.jinjin.memory.domain;

import java.util.List;

public record BenchmarkReport(
        int total,
        double top1,
        double recallAt5,
        double recallAt10,
        double mrr,
        double averageLatencyMs,
        double p95LatencyMs,
        List<BenchmarkCategoryResult> categories
) {
}
