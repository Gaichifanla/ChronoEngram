package com.jinjin.memory.application;

import com.jinjin.memory.domain.AddMemoryRequest;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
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
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;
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
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class DefaultMemoryServiceReliabilityTest {

    @Test
    void doesNotDropEventWithSameContentAndDifferentEntities(@TempDir Path tempDir) throws IOException {
        ServiceFixture fixture = createFixture(tempDir, new AtomicBoolean(false), new AtomicBoolean(false));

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

        // Recall must surface both 甲机房 and 乙机房 rather than collapsing by content alone
        ContextPack pack = fixture.service.selectContext(RecallRequest.of("日常巡检", 5, 1500));
        assertFalse(pack.abstained());
        List<String> recalledIds = pack.selectedMemories().stream().map(m -> m.eventId()).toList();
        assertTrue(recalledIds.contains(first.id()), "Expected first event (甲机房) in ContextPack");
        assertTrue(recalledIds.contains(second.id()), "Expected second event (乙机房) in ContextPack");
    }

    @Test
    void dedupOnlySuppressesImmediateIdenticalRetriesNotCrossDayOrDifferentMetadata() {
        Instant t0 = Instant.parse("2026-12-20T09:00:00Z");
        MemoryEvent base = event("e1", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0, t0);

        // 1. Exact retry 2 seconds later -> suppressed as duplicate
        MemoryEvent immediateRetry = event("e2", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusSeconds(2), t0.plusSeconds(2));
        assertTrue(DefaultMemoryService.isExactDuplicate(base, immediateRetry));

        // 2. Different entity immediately -> MUST NOT dedup
        MemoryEvent diffEntity = event("e3", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("乙机房"), List.of("运维"), "mcp-client", t0.plusSeconds(1), t0.plusSeconds(1));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, diffEntity));

        // 3. Same content & entity next day (cross-date inspection) -> MUST NOT dedup
        MemoryEvent nextDay = event("e4", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusSeconds(86_400), t0.plusSeconds(86_400));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, nextDay));

        // 4. Same content & entity 30 seconds later (outside tight retry window) -> MUST NOT dedup
        MemoryEvent laterSameDay = event("e5", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusSeconds(30), t0.plusSeconds(30));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, laterSameDay));
    }

    @Test
    void faultInjectionOnDerivedIndexesPreservesDurableEventAndHealsOnConsolidation(@TempDir Path tempDir) throws IOException {
        AtomicBoolean failTimeline = new AtomicBoolean(false);
        AtomicBoolean failAssociative = new AtomicBoolean(false);
        ServiceFixture fixture = createFixture(tempDir, failTimeline, failAssociative);

        // Seed initial event cleanly
        MemoryEvent e1 = fixture.service.add(new AddMemoryRequest(
                "极光网关计划周五升级。", "极光网关升级", EventType.OBSERVATION, List.of("极光网关"), "user"
        ));

        // Inject failures into BOTH timeline and associative secondary indexes during write #2
        failTimeline.set(true);
        failAssociative.set(true);

        MemoryEvent e2 = fixture.service.add(new AddMemoryRequest(
                "更正：极光网关升级改期到下周二凌晨并启用金丝雀回滚。",
                "极光网关升级", EventType.CORRECTION, List.of("极光网关", "金丝雀回滚"), "user"
        ));

        // Primary durable storage MUST hold both events, and pending repair MUST be tracked
        assertEquals(2, fixture.memoryRepo.load().size());
        assertEquals(1, fixture.service.pendingIndexRepairCount(),
                "Failed derived index updates must be tracked for compensation");
        assertTrue(fixture.timelineRepo.loadRelations().isEmpty(),
                "Timeline relation should be missing while timeline fault is active");

        // Recover downstream faults and trigger consolidation -> heals all missing derived indexes
        failTimeline.set(false);
        failAssociative.set(false);
        fixture.service.consolidateAssociativeMemory(false);

        assertEquals(0, fixture.service.pendingIndexRepairCount(), "Pending repairs should be cleared after healing");
        List<MemoryEventRelation> relations = fixture.timelineRepo.loadRelations();
        assertTrue(relations.stream().anyMatch(r -> r.fromEventId().equals(e1.id())
                        && r.toEventId().equals(e2.id())
                        && r.type() == EventRelationType.CORRECTS),
                "Timeline CORRECTS relation must be restored");

        ContextPack pack = fixture.service.selectContext(RecallRequest.of("金丝雀回滚", 5, 1500));
        assertFalse(pack.abstained());
        assertEquals(e2.id(), pack.selectedMemories().getFirst().eventId(),
                "Repaired associative index must immediately recall the previously failed event");
    }

    @Test
    void crashRecoveryViaConsolidatorBackfillsMissingTimelineAndAssociativeIndexes(@TempDir Path tempDir) throws IOException {
        ServiceFixture fixture = createFixture(tempDir, new AtomicBoolean(false), new AtomicBoolean(false));

        // Simulate a hard crash immediately after primary repository.append(): zero foreground indexing happened
        Instant t1 = Instant.parse("2026-12-20T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-20T11:00:00Z");
        MemoryEvent e1 = event("crash-1", "账单服务迁移", EventType.OBSERVATION,
                "账单服务准备切到新集群。", List.of("账单服务"), List.of(), "user", t1, t1);
        MemoryEvent e2 = event("crash-2", "账单服务迁移", EventType.CORRECTION,
                "更正：账单服务迁移暂停，等待压测验收。", List.of("账单服务", "压测验收"), List.of(), "user", t2, t2);
        fixture.memoryRepo.appendAll(List.of(e1, e2));

        assertEquals(0L, fixture.assocRepo.countEngrams());
        assertTrue(fixture.timelineRepo.loadRelations().isEmpty());

        // Background Minor consolidation alone recovers both associative postings and timeline CORRECTS edge
        fixture.consolidator.consolidateMinor();

        assertEquals(2L, fixture.assocRepo.countEngrams());
        assertTrue(fixture.timelineRepo.loadRelations().stream().anyMatch(r ->
                r.fromEventId().equals("crash-1") && r.toEventId().equals("crash-2")
                        && r.type() == EventRelationType.CORRECTS));

        ContextPack pack = fixture.service.selectContext(RecallRequest.of("账单服务迁移", 5, 1500));
        assertFalse(pack.abstained());
        assertEquals("crash-2", pack.selectedMemories().getFirst().eventId());
    }

    private record ServiceFixture(
            DefaultMemoryService service,
            JsonlMemoryRepository memoryRepo,
            JsonlMemoryTimelineRepository timelineRepo,
            JsonlAssociativeMemoryRepository assocRepo,
            AssociativeConsolidator consolidator
    ) {
    }

    private static ServiceFixture createFixture(
            Path dir,
            AtomicBoolean failTimeline,
            AtomicBoolean failAssociative
    ) throws IOException {
        JsonlMemoryRepository memoryRepo = new JsonlMemoryRepository(dir.resolve("memories.jsonl"));
        JsonlMemoryGraphRepository graphRepo = new JsonlMemoryGraphRepository(dir.resolve("graph"));
        JsonlMemoryTimelineRepository rawTimelineRepo = new JsonlMemoryTimelineRepository(dir.resolve("timeline"));
        MemoryTimelineRepository faultTimelineRepo = new MemoryTimelineRepository() {
            @Override public List<MemoryEventRelation> loadRelations() throws IOException { return rawTimelineRepo.loadRelations(); }
            @Override public void append(MemoryEventRelation relation) throws IOException {
                if (failTimeline.get()) {
                    throw new IOException("Injected timeline write failure");
                }
                rawTimelineRepo.append(relation);
            }
            @Override public void replaceAll(List<MemoryEventRelation> relations) throws IOException { rawTimelineRepo.replaceAll(relations); }
        };

        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(dir.resolve("associative"));
        AssociativeMemoryEngine assocEngine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder()) {
            @Override
            public void learn(MemoryEvent record) throws IOException {
                if (failAssociative.get()) {
                    throw new IOException("Injected associative index failure");
                }
                super.learn(record);
            }
        };

        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                "test-ns", memoryRepo, rawTimelineRepo, assocRepo, assocEngine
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
                new MemoryTimelineIndexer(faultTimelineRepo),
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
        return new ServiceFixture(service, memoryRepo, rawTimelineRepo, assocRepo, consolidator);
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
        return new MemoryEvent(
                id, topic, type, content, content, tags, entities, "", "", "",
                List.of(), TemporalRange.point(occurredAt, TemporalPrecision.EXACT, "", 0.9),
                learnedAt, source, 0.95, false
        );
    }
}
