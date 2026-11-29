package com.jinjin.memory.application;

import com.jinjin.memory.domain.BenchmarkQuestion;
import com.jinjin.memory.domain.MemoryEvent;

import java.util.List;

public record GeneratedLifeDataset(
        List<MemoryEvent> events,
        List<BenchmarkQuestion> questions
) {
}
