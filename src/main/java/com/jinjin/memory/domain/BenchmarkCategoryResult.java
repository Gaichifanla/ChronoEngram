package com.jinjin.memory.domain;

public record BenchmarkCategoryResult(
        String category,
        int total,
        double top1,
        double recallAt5,
        double recallAt10,
        double mrr
) {
}
