package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.MemoryEvent;

public record RetrievedCandidate(
        MemoryEvent event,
        double signalScore
) {
    public static RetrievedCandidate of(MemoryEvent event) {
        return new RetrievedCandidate(event, 0.0);
    }
}
