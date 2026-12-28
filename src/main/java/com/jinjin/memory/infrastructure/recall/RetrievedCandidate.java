package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.MemoryEvent;

import java.util.List;

public record RetrievedCandidate(
        MemoryEvent event,
        double signalScore,
        String reason,
        List<String> recallPath
) {
    public RetrievedCandidate {
        reason = reason == null ? "" : reason;
        recallPath = recallPath == null ? List.of() : List.copyOf(recallPath);
    }

    public RetrievedCandidate(MemoryEvent event, double signalScore) {
        this(event, signalScore, "", List.of());
    }

    public static RetrievedCandidate of(MemoryEvent event) {
        return new RetrievedCandidate(event, 0.0, "", List.of());
    }
}
