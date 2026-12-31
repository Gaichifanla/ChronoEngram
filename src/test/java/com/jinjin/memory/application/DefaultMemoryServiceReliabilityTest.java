package com.jinjin.memory.application;

import com.jinjin.memory.domain.AddMemoryRequest;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.MemoryLayer;
import com.jinjin.memory.domain.MemoryLink;
import com.jinjin.memory.domain.MemoryNode;
import com.jinjin.memory.domain.MemoryUnit;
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
import com.jinjin.memory.infrastructure.persistence.MemoryGraphRepository;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class DefaultMemoryServiceReliabilityTest {

    @Test
    void doesNotDropEventWithSameContentAndDifferentEntities(@TempDir Path tempDir) throws IOException {
        ServiceFixture fixture = createFixture(tempDir, new AtomicBoolean(false), new AtomicBoolean(false), new AtomicBoolean(false));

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
    void crossDateIdenticalEventsWithSameEntityAreBothPersistedAndRecalled(@TempDir Path tempDir) throws IOException {
        ServiceFixture fixture = createFixture(tempDir, new AtomicBoolean(false), new AtomicBoolean(false), new AtomicBoolean(false));

        Instant day1 = Instant.parse("2026-12-20T09:00:00Z");
        Instant day2 = Instant.parse("2026-12-21T09:00:00Z");
        MemoryEvent e1 = event("inspect-1", "日常巡检", EventType.OBSERVATION,
                "今天完成巡检。", List.of("甲机房"), List.of(), "mcp-client", day1, day1);
        MemoryEvent e2 = event("inspect-2", "日常巡检", EventType.OBSERVATION,
                "今天完成巡检。", List.of("甲机房"), List.of(), "mcp-client", day2, day2);
        fixture.memoryRepo.appendAll(List.of(e1, e2));
        fixture.consolidator.consolidateMinor();

        assertEquals(2, fixture.memoryRepo.load().size());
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

        // 1. Exact 5000ms boundary -> duplicate
        MemoryEvent at5000ms = event("e2", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusMillis(5000), t0.plusMillis(5000));
        assertTrue(DefaultMemoryService.isExactDuplicate(base, at5000ms));

        // 2. 5001ms and 5900ms -> MUST NOT dedup (no toSeconds() truncation bug)
        MemoryEvent at5001ms = event("e3", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusMillis(5001), t0.plusMillis(5001));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, at5001ms));

        MemoryEvent at5900ms = event("e4", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusMillis(5900), t0.plusMillis(5900));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, at5900ms));

        // 3. Different entity immediately -> MUST NOT dedup
        MemoryEvent diffEntity = event("e5", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("乙机房"), List.of("运维"), "mcp-client", t0.plusSeconds(1), t0.plusSeconds(1));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, diffEntity));

        // 4. Cross-day -> MUST NOT dedup
        MemoryEvent nextDay = event("e6", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client", t0.plusSeconds(86_400), t0.plusSeconds(86_400));
        assertFalse(DefaultMemoryService.isExactDuplicate(base, nextDay));

        // 5. Same occurred start, different occurred end -> MUST NOT dedup
        MemoryEvent rangeOneDay = eventWithRange("e7", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client",
                new TemporalRange(t0, t0.plusSeconds(3600), TemporalPrecision.EXACT, "", 0.9), t0);
        MemoryEvent rangeTwoDays = eventWithRange("e8", "日常巡检", EventType.OBSERVATION, "今天完成巡检。",
                List.of("甲机房"), List.of("运维"), "mcp-client",
                new TemporalRange(t0, t0.plusSeconds(86_400), TemporalPrecision.EXACT, "", 0.9), t0.plusSeconds(1));
        assertFalse(DefaultMemoryService.isExactDuplicate(rangeOneDay, rangeTwoDays));
    }

    @Test
    void faultInjectionOnDerivedIndexesPreservesDurableEventAndHealsOnConsolidation(@TempDir Path tempDir) throws IOException {
        AtomicBoolean failTimeline = new AtomicBoolean(false);
        AtomicBoolean failGraph = new AtomicBoolean(false);
        AtomicBoolean failAssociative = new AtomicBoolean(false);
        ServiceFixture fixture = createFixture(tempDir, failTimeline, failGraph, failAssociative);

        MemoryEvent e1 = fixture.service.add(new AddMemoryRequest(
                "极光网关计划周五升级。", "极光网关升级", EventType.OBSERVATION, List.of("极光网关"), "user"
        ));

        failTimeline.set(true);
        failGraph.set(true);
        failAssociative.set(true);

        MemoryEvent e2 = fixture.service.add(new AddMemoryRequest(
                "更正：极光网关升级改期到下周二凌晨并启用金丝雀回滚。",
                "极光网关升级", EventType.CORRECTION, List.of("极光网关", "金丝雀回滚"), "user"
        ));

        assertEquals(2, fixture.memoryRepo.load().size());
        assertEquals(1, fixture.service.pendingIndexRepairCount());
        assertTrue(fixture.timelineRepo.loadRelations().isEmpty());
        assertTrue(fixture.graphRepo.findExistingTraceIds(List.of(e2.id())).isEmpty());

        failTimeline.set(false);
        failGraph.set(false);
        failAssociative.set(false);
        fixture.service.consolidateAssociativeMemory(false);

        assertEquals(0, fixture.service.pendingIndexRepairCount());
        assertEquals(1, fixture.timelineRepo.loadRelations().size());
        assertTrue(fixture.graphRepo.findExistingTraceIds(List.of(e2.id())).contains(e2.id()));

        ContextPack pack = fixture.service.selectContext(RecallRequest.of("金丝雀回滚", 5, 1500));
        assertFalse(pack.abstained());
        assertEquals(e2.id(), pack.selectedMemories().getFirst().eventId());
    }

    @Test
    void backgroundConsolidationFollowedByForegroundRepairIsStrictlyIdempotent(@TempDir Path tempDir) throws IOException {
        AtomicBoolean failTimeline = new AtomicBoolean(false);
        AtomicBoolean failGraph = new AtomicBoolean(false);
        AtomicBoolean failAssociative = new AtomicBoolean(false);
        ServiceFixture fixture = createFixture(tempDir, failTimeline, failGraph, failAssociative);

        fixture.service.add(new AddMemoryRequest(
                "极光网关计划周五升级。", "极光网关升级", EventType.OBSERVATION, List.of("极光网关"), "user"
        ));

        // Fail all three derived indexes on write #2
        failTimeline.set(true);
        failGraph.set(true);
        failAssociative.set(true);
        MemoryEvent e2 = fixture.service.add(new AddMemoryRequest(
                "更正：极光网关升级改期到下周二凌晨并启用金丝雀回滚。",
                "极光网关升级", EventType.CORRECTION, List.of("极光网关", "金丝雀回滚"), "user"
        ));
        assertEquals(1, fixture.service.pendingIndexRepairCount());

        // Recover downstream faults
        failTimeline.set(false);
        failGraph.set(false);
        failAssociative.set(false);

        // Simulate an external background worker (without foreground hook) repairing first
        AssociativeConsolidator externalWorker = new AssociativeConsolidator(
                "test-ns", fixture.memoryRepo, fixture.timelineRepo, fixture.assocRepo, fixture.assocEngine,
                fixture.indexer, fixture.recallEngine::invalidate
        );
        externalWorker.consolidateMinor();

        // Foreground pending queue still holds e2; now run foreground repair on top of background repair
        assertEquals(1, fixture.service.pendingIndexRepairCount());
        fixture.service.repairPendingIndexes();
        assertEquals(0, fixture.service.pendingIndexRepairCount());

        // Verify strict idempotency across ALL three derived indexes
        assertEquals(1, fixture.timelineRepo.loadRelations().size(),
                "Timeline relation count must remain 1 after both background and foreground repair");
        assertEquals(2L, fixture.assocRepo.countEngrams(),
                "Associative engram count must remain 2");
        List<MemoryUnit> canaryUnits = fixture.assocRepo.findUnitsByNormalizedLabels(List.of("金丝雀回滚"));
        assertEquals(1, canaryUnits.size());
        assertEquals(1L, canaryUnits.getFirst().occurrenceCount(),
                "Unit occurrenceCount must remain 1 and never double-count");
        long traceNodesForE2 = fixture.graphRepo.loadNodes().stream()
                .filter(n -> n.layer() == MemoryLayer.TRACE && n.id().equals(e2.id()))
                .count();
        assertEquals(1L, traceNodesForE2, "Graph TRACE node for e2 must exist exactly once");
    }

    @Test
    void deletedEventIsNeverResurrectedByPendingRepairOrConsolidation(@TempDir Path tempDir) throws IOException {
        AtomicBoolean failTimeline = new AtomicBoolean(false);
        AtomicBoolean failGraph = new AtomicBoolean(false);
        AtomicBoolean failAssociative = new AtomicBoolean(false);
        ServiceFixture fixture = createFixture(tempDir, failTimeline, failGraph, failAssociative);

        fixture.service.add(new AddMemoryRequest(
                "极光网关计划周五升级。", "极光网关升级", EventType.OBSERVATION, List.of("极光网关"), "user"
        ));

        failTimeline.set(true);
        failGraph.set(true);
        failAssociative.set(true);
        MemoryEvent e2 = fixture.service.add(new AddMemoryRequest(
                "更正：极光网关升级改期到下周二凌晨并启用蓝绿切换。",
                "极光网关升级", EventType.CORRECTION, List.of("极光网关", "蓝绿切换"), "user"
        ));
        assertEquals(1, fixture.service.pendingIndexRepairCount());

        failTimeline.set(false);
        failGraph.set(false);
        failAssociative.set(false);

        // Case A: simulate delete directly at storage layer (worst-case race where repair task is still queued)
        assertTrue(fixture.memoryRepo.softDelete(e2.id()));
        assertEquals(1, fixture.service.pendingIndexRepairCount());

        // Running foreground repair AND background Minor/Major consolidation MUST NOT resurrect e2's indexes
        fixture.service.repairPendingIndexes();
        fixture.consolidator.consolidateMinor();
        fixture.consolidator.consolidateMajor();

        assertEquals(0, fixture.service.pendingIndexRepairCount());
        assertTrue(fixture.timelineRepo.loadRelations().isEmpty(),
                "Deleted event must not get timeline relations recreated by repair");
        assertFalse(fixture.assocRepo.hasEngram(e2.id()),
                "Deleted event must not get associative postings recreated by repair");
        assertTrue(fixture.graphRepo.findExistingTraceIds(List.of(e2.id())).isEmpty(),
                "Deleted event must not get graph TRACE node recreated by repair");

        ContextPack pack = fixture.service.selectContext(RecallRequest.of("蓝绿切换", 5, 1500));
        assertTrue(pack.abstained() || pack.selectedMemories().stream().noneMatch(m -> m.eventId().equals(e2.id())),
                "Deleted event must never appear in recall results");

        // Case B: delete via DefaultMemoryService.deleteByPrefix cleans all 3 derived indexes immediately
        MemoryEvent e3 = fixture.service.add(new AddMemoryRequest(
                "极光网关启用限流熔断策略。", "极光网关升级", EventType.UPDATE, List.of("极光网关", "限流熔断"), "user"
        ));
        assertTrue(fixture.assocRepo.hasEngram(e3.id()));
        assertFalse(fixture.timelineRepo.loadRelations().isEmpty());
        assertTrue(fixture.graphRepo.findExistingTraceIds(List.of(e3.id())).contains(e3.id()));

        assertTrue(fixture.service.deleteByPrefix(e3.id()));
        assertFalse(fixture.assocRepo.hasEngram(e3.id()));
        assertTrue(fixture.timelineRepo.loadRelations().isEmpty());
        assertTrue(fixture.graphRepo.findExistingTraceIds(List.of(e3.id())).isEmpty());
    }

    @Test
    void concurrentRepairThreadsRemainStrictlyIdempotent(@TempDir Path tempDir) throws Exception {
        AtomicBoolean failTimeline = new AtomicBoolean(false);
        AtomicBoolean failGraph = new AtomicBoolean(false);
        AtomicBoolean failAssociative = new AtomicBoolean(false);
        ServiceFixture fixture = createFixture(tempDir, failTimeline, failGraph, failAssociative);

        fixture.service.add(new AddMemoryRequest(
                "极光网关计划周五升级。", "极光网关升级", EventType.OBSERVATION, List.of("极光网关"), "user"
        ));

        failTimeline.set(true);
        failGraph.set(true);
        failAssociative.set(true);
        MemoryEvent e2 = fixture.service.add(new AddMemoryRequest(
                "更正：极光网关升级改为双活灰度发布。",
                "极光网关升级", EventType.CORRECTION, List.of("极光网关", "双活灰度"), "user"
        ));

        failTimeline.set(false);
        failGraph.set(false);
        failAssociative.set(false);

        AssociativeConsolidator externalWorker = new AssociativeConsolidator(
                "test-ns", fixture.memoryRepo, fixture.timelineRepo, fixture.assocRepo, fixture.assocEngine,
                fixture.indexer, fixture.recallEngine::invalidate
        );

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> f1 = pool.submit(() -> {
                ready.countDown();
                start.await();
                fixture.service.repairPendingIndexes();
                return null;
            });
            Future<?> f2 = pool.submit(() -> {
                ready.countDown();
                start.await();
                externalWorker.consolidateMinor();
                return null;
            });
            ready.await();
            start.countDown();
            f1.get();
            f2.get();
        }

        assertEquals(0, fixture.service.pendingIndexRepairCount());
        assertEquals(1, fixture.timelineRepo.loadRelations().size(), "Concurrent repair must produce exactly 1 relation");
        assertEquals(2L, fixture.assocRepo.countEngrams(), "Concurrent repair must produce exactly 2 engrams");
        List<MemoryUnit> units = fixture.assocRepo.findUnitsByNormalizedLabels(List.of("双活灰度"));
        assertEquals(1, units.size());
        assertEquals(1L, units.getFirst().occurrenceCount(), "Concurrent repair must not double-increment occurrenceCount");
        long traceCount = fixture.graphRepo.loadNodes().stream()
                .filter(n -> n.layer() == MemoryLayer.TRACE && n.id().equals(e2.id()))
                .count();
        assertEquals(1L, traceCount, "Concurrent repair must produce exactly 1 TRACE node");
    }

    @Test
    void crashRecoveryViaConsolidatorBackfillsAllThreeDerivedIndexesIncludingGraph(@TempDir Path tempDir) throws IOException {
        ServiceFixture fixture = createFixture(tempDir, new AtomicBoolean(false), new AtomicBoolean(false), new AtomicBoolean(false));

        // Simulate a hard JVM crash immediately after primary repository.append(): zero foreground indexing happened
        Instant t1 = Instant.parse("2026-12-20T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-20T11:00:00Z");
        MemoryEvent e1 = event("crash-1", "账单服务迁移", EventType.OBSERVATION,
                "账单服务准备切到新集群。", List.of("账单服务"), List.of(), "user", t1, t1);
        MemoryEvent e2 = event("crash-2", "账单服务迁移", EventType.CORRECTION,
                "更正：账单服务迁移暂停，等待压测验收。", List.of("账单服务", "压测验收"), List.of(), "user", t2, t2);
        fixture.memoryRepo.appendAll(List.of(e1, e2));

        assertEquals(0L, fixture.assocRepo.countEngrams());
        assertTrue(fixture.timelineRepo.loadRelations().isEmpty());
        assertTrue(fixture.graphRepo.loadNodes().isEmpty());
        assertEquals(0, fixture.service.pendingIndexRepairCount(), "In-memory queue is empty after JVM restart");

        // Fresh restart consolidator recovers associative postings, timeline CORRECTS edge, AND hierarchical graph
        fixture.consolidator.consolidateMinor();

        assertEquals(2L, fixture.assocRepo.countEngrams());
        assertTrue(fixture.timelineRepo.loadRelations().stream().anyMatch(r ->
                r.fromEventId().equals("crash-1") && r.toEventId().equals("crash-2")
                        && r.type() == EventRelationType.CORRECTS));

        List<MemoryNode> graphNodes = fixture.graphRepo.loadNodes();
        assertTrue(graphNodes.stream().anyMatch(n -> n.layer() == MemoryLayer.TRACE && n.id().equals("crash-1")),
                "Hierarchical graph TRACE node for crash-1 must be recovered after JVM restart");
        assertTrue(graphNodes.stream().anyMatch(n -> n.layer() == MemoryLayer.TRACE && n.id().equals("crash-2")),
                "Hierarchical graph TRACE node for crash-2 must be recovered after JVM restart");
        assertFalse(fixture.graphRepo.loadLinks().isEmpty(), "Hierarchical graph links must be recovered");
        assertTrue(fixture.recallEngine.hasGraph(), "HierarchicalRecallEngine must observe recovered graph");

        ContextPack pack = fixture.service.selectContext(RecallRequest.of("账单服务迁移", 5, 1500));
        assertFalse(pack.abstained());
        assertEquals("crash-2", pack.selectedMemories().getFirst().eventId());
    }

    private record ServiceFixture(
            DefaultMemoryService service,
            JsonlMemoryRepository memoryRepo,
            JsonlMemoryTimelineRepository timelineRepo,
            JsonlMemoryGraphRepository graphRepo,
            JsonlAssociativeMemoryRepository assocRepo,
            AssociativeMemoryEngine assocEngine,
            MemoryIndexer indexer,
            HierarchicalRecallEngine recallEngine,
            AssociativeConsolidator consolidator
    ) {
    }

    private static ServiceFixture createFixture(
            Path dir,
            AtomicBoolean failTimeline,
            AtomicBoolean failGraph,
            AtomicBoolean failAssociative
    ) throws IOException {
        JsonlMemoryRepository memoryRepo = new JsonlMemoryRepository(dir.resolve("memories.jsonl"));
        JsonlMemoryGraphRepository rawGraphRepo = new JsonlMemoryGraphRepository(dir.resolve("graph"));
        MemoryGraphRepository faultGraphRepo = new MemoryGraphRepository() {
            @Override public Optional<MemoryNode> findNodeByLayerAndLabel(String layer, String label) throws IOException {
                return rawGraphRepo.findNodeByLayerAndLabel(layer, label);
            }
            @Override public void appendNode(MemoryNode node) throws IOException { appendNodes(List.of(node)); }
            @Override public void appendNodes(List<MemoryNode> nodes) throws IOException {
                if (failGraph.get()) {
                    throw new IOException("Injected graph write failure");
                }
                rawGraphRepo.appendNodes(nodes);
            }
            @Override public void appendLink(MemoryLink link) throws IOException { appendLinks(List.of(link)); }
            @Override public void appendLinks(List<MemoryLink> links) throws IOException {
                if (failGraph.get()) {
                    throw new IOException("Injected graph link failure");
                }
                rawGraphRepo.appendLinks(links);
            }
            @Override public List<MemoryNode> loadNodes() throws IOException { return rawGraphRepo.loadNodes(); }
            @Override public List<MemoryLink> loadLinks() throws IOException { return rawGraphRepo.loadLinks(); }
            @Override public void clear() throws IOException { rawGraphRepo.clear(); }
            @Override public void deleteTraceNode(String eventId) throws IOException { rawGraphRepo.deleteTraceNode(eventId); }
        };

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
            @Override public void deleteRelationsForEvent(String eventId) throws IOException { rawTimelineRepo.deleteRelationsForEvent(eventId); }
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

        MemoryIndexer indexer = new MemoryIndexer(faultGraphRepo);
        HierarchicalRecallEngine recallEngine = new HierarchicalRecallEngine(rawGraphRepo);
        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                "test-ns", memoryRepo, rawTimelineRepo, assocRepo, assocEngine, indexer, recallEngine::invalidate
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
                rawGraphRepo,
                indexer,
                new MemoryTimelineIndexer(faultTimelineRepo),
                new EventTemporalParser(ZoneId.of("Asia/Shanghai")),
                new TopicKeyResolver(),
                new BenchmarkQuestionWriter(dir.resolve("bench.jsonl")),
                new SemanticEnricher(Optional.empty()),
                Optional.empty(),
                searchEngine,
                recallEngine,
                assocEngine,
                consolidator,
                pipeline,
                dir.resolve("keywords.idx"),
                true
        );
        return new ServiceFixture(service, memoryRepo, rawTimelineRepo, rawGraphRepo, assocRepo, assocEngine, indexer, recallEngine, consolidator);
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
