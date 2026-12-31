package com.jinjin.memory.application;

import com.jinjin.memory.domain.AddMemoryRequest;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.associative.AssociativeConsolidator;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
import com.jinjin.memory.infrastructure.associative.SparseUnitEncoder;
import com.jinjin.memory.infrastructure.persistence.BenchmarkQuestionWriter;
import com.jinjin.memory.infrastructure.persistence.JsonlAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryTimelineRepository;
import com.jinjin.memory.infrastructure.recall.AssociativeRetriever;
import com.jinjin.memory.infrastructure.recall.HybridRecallPipeline;
import com.jinjin.memory.infrastructure.recall.InMemoryLexicalRetriever;
import com.jinjin.memory.infrastructure.search.ContextPackSelector;
import com.jinjin.memory.infrastructure.search.HierarchicalRecallEngine;
import com.jinjin.memory.infrastructure.search.SearchEngine;
import com.jinjin.memory.infrastructure.semantic.SemanticEnricher;
import com.jinjin.memory.infrastructure.temporal.EventTemporalParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class DefaultMemoryServiceDedupTest {

    @Test
    void doesNotDropEventWithSameContentAndDifferentEntities(@TempDir Path tempDir) throws IOException {
        ServiceFixture fixture = createFixture(tempDir);

        MemoryEvent first = fixture.service.add(new AddMemoryRequest(
                "今天完成巡检。", "日常巡检", EventType.OBSERVATION, List.of("甲机房"), "mcp-client"
        ));
        MemoryEvent second = fixture.service.add(new AddMemoryRequest(
                "今天完成巡检。", "日常巡检", EventType.OBSERVATION, List.of("乙机房"), "mcp-client"
        ));

        assertNotEquals(first.id(), second.id(), "Events with different entities must never be collapsed by dedup");
        assertTrue(first.entities().contains("甲机房"));
        assertTrue(second.entities().contains("乙机房"));

        List<MemoryEvent> persisted = fixture.memoryRepo.load();
        assertEquals(2, persisted.size(), "Both events must be durably persisted on disk");

        ContextPack pack = fixture.service.selectContext(RecallRequest.of("日常巡检", 5, 1500));
        assertFalse(pack.abstained());
        List<String> recalledIds = pack.selectedMemories().stream().map(m -> m.eventId()).toList();
        assertTrue(recalledIds.contains(first.id()), "Expected first event (甲机房) in ContextPack");
        assertTrue(recalledIds.contains(second.id()), "Expected second event (乙机房) in ContextPack");
    }

    @Test
    void immediateIdenticalRetryIsSuppressed(@TempDir Path tempDir) throws IOException {
        ServiceFixture fixture = createFixture(tempDir);

        MemoryEvent first = fixture.service.add(new AddMemoryRequest(
                "今天完成巡检。", "日常巡检", EventType.OBSERVATION, List.of("甲机房"), "mcp-client"
        ));
        MemoryEvent retry = fixture.service.add(new AddMemoryRequest(
                "今天完成巡检。", "日常巡检", EventType.OBSERVATION, List.of("甲机房"), "mcp-client"
        ));

        assertEquals(first.id(), retry.id(), "Immediate identical retry within 5s window should be idempotent");
        assertEquals(1, fixture.memoryRepo.load().size());
    }

    @Test
    void crossDateIdenticalEventsWithSameEntityAreBothRecalled(@TempDir Path tempDir) throws IOException {
        ServiceFixture fixture = createFixture(tempDir);

        Instant day1 = Instant.parse("2026-12-20T09:00:00Z");
        Instant day2 = Instant.parse("2026-12-21T09:00:00Z");
        MemoryEvent e1 = event("inspect-1", "日常巡检", EventType.OBSERVATION,
                "今天完成巡检。", List.of("甲机房"), List.of(), "mcp-client", day1, day1);
        MemoryEvent e2 = event("inspect-2", "日常巡检", EventType.OBSERVATION,
                "今天完成巡检。", List.of("甲机房"), List.of(), "mcp-client", day2, day2);
        fixture.memoryRepo.appendAll(List.of(e1, e2));
        fixture.consolidator.consolidateMinor();

        ContextPack pack = fixture.service.selectContext(RecallRequest.of("日常巡检", 5, 1500));
        assertFalse(pack.abstained());
        List<String> recalledIds = pack.selectedMemories().stream().map(m -> m.eventId()).toList();
        assertEquals(2, recalledIds.size(), "Cross-date identical inspections for same entity must both be recalled");
        assertTrue(recalledIds.contains("inspect-1"));
        assertTrue(recalledIds.contains("inspect-2"));
    }

    @Test
    void dedupWindowBoundaryAndOccurredEndSemanticsAreExact() {
        Instant t0 = Instant.parse("2026-12-20T09:00:00Z");
        MemoryEvent base = event("e1", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0, t0);

        // Exact 5000ms boundary -> duplicate
        MemoryEvent at5000ms = event("e2", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusMillis(5000), t0.plusMillis(5000));
        assertTrue(DefaultMemoryService.isExactDuplicate(base, at5000ms));

        // 5001ms and 5900ms -> MUST NOT dedup
        MemoryEvent at5001ms = event("e3", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusMillis(5001), t0.plusMillis(5001));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, at5001ms));

        MemoryEvent at5900ms = event("e4", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusMillis(5900), t0.plusMillis(5900));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, at5900ms));

        // Different entity immediately -> MUST NOT dedup
        MemoryEvent diffEntity = event("e5", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("乙机房"), List.of("运维"), "mcp-client", t0.plusSeconds(1), t0.plusSeconds(1));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, diffEntity));

        // Cross-day -> MUST NOT dedup
        MemoryEvent nextDay = event("e6", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusSeconds(86_400), t0.plusSeconds(86_400));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, nextDay));

        // Same occurred start, different occurred end -> MUST NOT dedup
        MemoryEvent rangeOneHour = eventWithRange("e7", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client",
                new TemporalRange(t0, t0.plusSeconds(3600), TemporalPrecision.EXACT, "", 0.9), t0);
        MemoryEvent rangeOneDay = eventWithRange("e8", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client",
                new TemporalRange(t0, t0.plusSeconds(86_400), TemporalPrecision.EXACT, "", 0.9), t0.plusSeconds(1));
        assertFalse(DefaultMemoryService.isExactDuplicate(rangeOneHour, rangeOneDay));
    }

    private record ServiceFixture(
            DefaultMemoryService service,
            JsonlMemoryRepository memoryRepo,
            AssociativeConsolidator consolidator
    ) {
    }

    private static ServiceFixture createFixture(Path dir) throws IOException {
        JsonlMemoryRepository memoryRepo = new JsonlMemoryRepository(dir.resolve("memories.jsonl"));
        JsonlMemoryGraphRepository graphRepo = new JsonlMemoryGraphRepository(dir.resolve("graph"));
        JsonlMemoryTimelineRepository timelineRepo = new JsonlMemoryTimelineRepository(dir.resolve("timeline"));
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(dir.resolve("associative"));
        AssociativeMemoryEngine assocEngine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                "test-ns", memoryRepo, timelineRepo, assocRepo, assocEngine
        );
        SearchEngine searchEngine = new SearchEngine();
        HybridRecallPipeline pipeline = new HybridRecallPipeline(
                List.of(
                        new AssociativeRetriever(assocEngine, memoryRepo),
                        new InMemoryLexicalRetriever(memoryRepo, searchEngine)
                ),
                topics -> {
                    Map<String, List<MemoryEvent>> result = new LinkedHashMap<>();
                    for (MemoryEvent e : memoryRepo.findByTopicKeys(topics)) {
                        result.computeIfAbsent(e.topicKey(), ignored -> new ArrayList<>()).add(e);
                    }
                    return result;
                },
                new ContextPackSelector()
        );
        DefaultMemoryService service = new DefaultMemoryService(
                memoryRepo,
                graphRepo,
                new MemoryIndexer(graphRepo),
                new MemoryTimelineIndexer(timelineRepo),
                new EventTemporalParser(ZoneId.of("Asia/Shanghai")),
                new TopicKeyResolver(),
                new BenchmarkQuestionWriter(dir.resolve("bench.jsonl")),
                new SemanticEnricher(Optional.empty()),
                Optional.empty(),
                searchEngine,
                new HierarchicalRecallEngine(graphRepo),
                assocEngine,
                consolidator,
                pipeline,
                dir.resolve("keywords.idx"),
                true
        );
        return new ServiceFixture(service, memoryRepo, consolidator);
    }

    private static MemoryEvent event(
            String id,
            String topic,
            EventType type,
            String content,
            List<String> entities,
            List<String> tags,
            String source,
            Instant occurredAt,
            Instant learnedAt
    ) {
        return eventWithRange(id, topic, type, content, entities, tags, source,
                TemporalRange.point(occurredAt, TemporalPrecision.EXACT, "", 0.9), learnedAt);
    }

    private static MemoryEvent eventWithRange(
            String id,
            String topic,
            EventType type,
            String content,
            List<String> entities,
            List<String> tags,
            String source,
            TemporalRange occurredRange,
            Instant learnedAt
    ) {
        return new MemoryEvent(
                id, topic, type, content, content, tags, entities, "", "", "",
                List.of(), occurredRange,
                learnedAt, source, 0.95, false
        );
    }
}
