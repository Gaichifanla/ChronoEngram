package com.jinjin.memory.domain;

public record LifeSeedResult(
        int insertedEvents,
        int benchmarkQuestions,
        String benchmarkFile
) {
}
