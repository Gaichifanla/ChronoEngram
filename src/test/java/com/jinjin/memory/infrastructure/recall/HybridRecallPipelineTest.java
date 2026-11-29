package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.search.ContextPackSelector;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class HybridRecallPipelineTest {

    @Test
    void orchestratesPluggableRetrieversAndTimelineLoader() throws IOException {
        MemoryEvent oldEvent = event("e1", "张三离职", EventType.OBSERVATION,
                "张三上周一离职，我今天才知道。", Instant.parse("2026-11-29T01:00:00Z"));
        MemoryEvent corrected = event("e2", "张三离职", EventType.CORRECTION,
                "更正：张三实际离职日期是2026年11月18日。", Instant.parse("2026-11-29T03:00:00Z"));

        CandidateRetriever lexicalStub = new CandidateRetriever() {
            @Override public String name() { return "stub-lexical"; }
            @Override public RecallChannel channel() { return RecallChannel.LEXICAL; }
            @Override public List<RetrievedCandidate> retrieve(RecallContext ctx) {
                return List.of(RetrievedCandidate.of(oldEvent));
            }
        };

        CandidateRetriever vectorStub = new CandidateRetriever() {
            @Override public String name() { return "stub-vector"; }
            @Override public RecallChannel channel() { return RecallChannel.VECTOR; }
            @Override public List<RetrievedCandidate> retrieve(RecallContext ctx) {
                return List.of(new RetrievedCandidate(corrected, 0.88));
            }
        };

        TopicTimelineLoader timelineStub = topics -> Map.of("张三离职", List.of(oldEvent, corrected));

        HybridRecallPipeline pipeline = new HybridRecallPipeline(
                List.of(lexicalStub, vectorStub),
                timelineStub,
                new ContextPackSelector()
        );

        ContextPack pack = pipeline.execute(RecallRequest.of("张三离职", 5, 1000), Optional.empty());
        assertFalse(pack.abstained());
        assertEquals(2, pack.selectedMemories().size());
        assertEquals("e2", pack.selectedMemories().get(0).eventId());
        assertTrue(pack.selectedMemories().get(1).isSuperseded());
    }

    private static MemoryEvent event(String id, String topic, EventType type, String content, Instant learnedAt) {
        return new MemoryEvent(
                id, topic, type, content, content, List.of(), List.of(), "", "", "",
                List.of(), TemporalRange.point(learnedAt, TemporalPrecision.EXACT, "", 0.9),
                learnedAt, "user", 0.9, false
        );
    }
}
