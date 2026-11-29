package com.jinjin.memory.domain;

import java.time.Instant;
import java.util.List;

/**
 * Single memory item selected into a ContextPack, with provenance and supersession status.
 */
public record SelectedMemory(
        String eventId,
        String topicKey,
        EventType eventType,
        String originalContent,
        TemporalRange occurredTime,
        Instant learnedAt,
        String source,
        double score,
        double confidence,
        String matchReason,
        List<String> recallPath,
        String supersededByEventId,
        String latestCorrectionContent,
        int estimatedTokens
) {
    public boolean isSuperseded() {
        return supersededByEventId != null && !supersededByEventId.isBlank();
    }
}
