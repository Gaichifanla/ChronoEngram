package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.CompactionState;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.RecallMode;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryTimelineRepository;
import com.jinjin.memory.infrastructure.recall.AssociativeRetriever;
import com.jinjin.memory.infrastructure.recall.HybridRecallPipeline;
import com.jinjin.memory.infrastructure.recall.InMemoryLexicalRetriever;
import com.jinjin.memory.infrastructure.search.ContextPackSelector;
import com.jinjin.memory.infrastructure.search.SearchEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AssociativeMemoryEngineTest {

    @Test
    void multiHopSpreadingRecallsIndirectMemoryThroughPrimaryPipeline(@TempDir Path tempDir) throws IOException {
        JsonlMemoryRepository memoryRepo = new JsonlMemoryRepository(tempDir.resolve("memories.jsonl"));
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());

        Instant t1 = Instant.parse("2026-12-20T01:00:00Z");
        Instant t2 = Instant.parse("2026-12-21T02:00:00Z");
        Instant t3 = Instant.parse("2026-12-22T03:00:00Z");

        MemoryEvent e1 = event("e1", "极光网关研发", EventType.OBSERVATION,
                "陈明负责「极光网关」的核心架构研发。", List.of("陈明", "极光网关"), t1);
        MemoryEvent e2 = event("e2", "极光网关故障", EventType.OBSERVATION,
                "「极光网关」昨晚发生 Redis 连接池耗尽导致 OOM 故障。", List.of("极光网关", "Redis"), t2);
        MemoryEvent noise = event("e3", "周末超市", EventType.OBSERVATION,
                "周末去超市买了香蕉、橙子和牛奶。", List.of("超市"), t3);

        for (MemoryEvent e : List.of(e1, e2, noise)) {
            memoryRepo.append(e);
            engine.learn(e);
        }

        HybridRecallPipeline pipeline = new HybridRecallPipeline(
                List.of(
                        new AssociativeRetriever(engine, memoryRepo),
                        new InMemoryLexicalRetriever(memoryRepo, new SearchEngine())
                ),
                topics -> Map.of(),
                new ContextPackSelector()
        );

        // Query "陈明" — "陈明" never appears literally in e2, yet spreading (陈明 -> 极光网关 -> Redis/OOM) recalls both e1 and e2!
        ContextPack pack = pipeline.execute(RecallRequest.of("陈明", 5, 1500), Optional.empty());
        assertFalse(pack.abstained());
        List<String> recalledIds = pack.selectedMemories().stream().map(m -> m.eventId()).toList();
        assertTrue(recalledIds.contains("e1"), "Expected direct event e1 to be recalled");
        assertTrue(recalledIds.contains("e2"), "Expected 2-hop associated event e2 (Redis OOM) to be recalled");
        assertFalse(recalledIds.contains("e3"), "Unrelated noise memory must not be recalled");
    }

    @Test
    void hubSuppressionAndDirectedWeightsPreventGenericTermPollution(@TempDir Path tempDir) throws IOException {
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
        Instant now = Instant.parse("2026-12-20T00:00:00Z");

        // Verify asymmetric directed weight: rare -> common is stronger than common -> rare
        double wRareToCommon = AssociativeMemoryEngine.directedWeight(2, 2, 40, 100);
        double wCommonToRare = AssociativeMemoryEngine.directedWeight(2, 40, 2, 100);
        assertTrue(wRareToCommon > wCommonToRare * 3.0,
                "Directed weight from hub/common term to specific term must be sharply suppressed");

        // Seed 35 memories containing a generic hub entity "每周例会"
        for (int i = 0; i < 35; i++) {
            MemoryEvent generic = event("g" + i, "例会记录" + i, EventType.OBSERVATION,
                    "每周例会同步了常规行政安排编号" + i, List.of("每周例会"), now.plusSeconds(i));
            engine.learn(generic);
        }
        // Add 2 specific linked memories that also mention "每周例会"
        MemoryEvent target1 = event("t1", "星云数据库", EventType.OBSERVATION,
                "林婉在每周例会上接手了星云数据库分片改造。", List.of("林婉", "星云数据库", "每周例会"), now.plusSeconds(100));
        MemoryEvent target2 = event("t2", "星云数据库", EventType.OBSERVATION,
                "星云数据库分片改造采用一致性哈希路由。", List.of("星云数据库", "一致性哈希"), now.plusSeconds(101));
        engine.learn(target1);
        engine.learn(target2);

        List<AssociativeMemoryEngine.AssociativeCandidate> hits =
                engine.recallCandidates("林婉", 5, AssociativeMemoryEngine.RecallMode.FAST);
        List<String> ids = hits.stream().map(AssociativeMemoryEngine.AssociativeCandidate::eventId).toList();
        assertTrue(ids.contains("t1"), "Should recall direct hit t1");
        assertTrue(ids.contains("t2"), "Should recall 2-hop linked t2 via 星云数据库");
        assertTrue(ids.stream().noneMatch(id -> id.startsWith("g")),
                "Hub term 每周例会 must not leak unrelated generic memories into 林婉 recall, got: " + ids);

        MemoryUnit schemaUnit = new MemoryUnit("u0", MemoryUnitType.SCHEMA, "工作", 5, 0, 0.5, now, now);
        assertTrue(AssociativeMemoryEngine.isHub(schemaUnit, 10), "SCHEMA units must always be treated as hubs");
    }

    @Test
    void incrementalJsonlPersistenceReloadsCleanlyAndSupportsForget(@TempDir Path tempDir) throws IOException {
        Path assocDir = tempDir.resolve("associative");
        Instant now = Instant.parse("2026-12-20T00:00:00Z");

        MemoryEvent e1 = event("e1", "量化回测", EventType.OBSERVATION,
                "赵宁搭建了基于 DuckDB 的分钟级回测引擎。", List.of("赵宁", "DuckDB"), now);
        MemoryEvent e2 = event("e2", "引擎加速", EventType.OBSERVATION,
                "DuckDB 列式存储让回测延迟降到了 15ms。", List.of("DuckDB"), now.plusSeconds(60));

        JsonlAssociativeMemoryRepository writerRepo = new JsonlAssociativeMemoryRepository(assocDir);
        AssociativeMemoryEngine writerEngine = new AssociativeMemoryEngine(writerRepo, new SparseUnitEncoder());
        writerEngine.learn(e1);
        writerEngine.learn(e2);

        // Reload in a brand-new repository instance to verify append-only log reconstruction
        JsonlAssociativeMemoryRepository readerRepo = new JsonlAssociativeMemoryRepository(assocDir);
        AssociativeMemoryEngine readerEngine = new AssociativeMemoryEngine(readerRepo, new SparseUnitEncoder());
        assertEquals(2, readerRepo.countEngrams());
        List<AssociativeMemoryEngine.AssociativeCandidate> recalled =
                readerEngine.recallCandidates("赵宁", 5, AssociativeMemoryEngine.RecallMode.FAST);
        assertTrue(recalled.stream().anyMatch(c -> c.eventId().equals("e2")),
                "Reloaded repository should still recall 2-hop linked event e2");

        // Forget e2 and verify tombstone persists across reload
        readerEngine.forgetEvent("e2");
        JsonlAssociativeMemoryRepository afterForgetRepo = new JsonlAssociativeMemoryRepository(assocDir);
        AssociativeMemoryEngine afterForgetEngine = new AssociativeMemoryEngine(afterForgetRepo, new SparseUnitEncoder());
        assertEquals(1, afterForgetRepo.countEngrams());
        List<AssociativeMemoryEngine.AssociativeCandidate> afterForgetHits =
                afterForgetEngine.recallCandidates("赵宁", 5, AssociativeMemoryEngine.RecallMode.FAST);
        assertTrue(afterForgetHits.stream().noneMatch(c -> c.eventId().equals("e2")),
                "Forgotten event must not reappear after reload");
    }

    @Test
    void associativeChannelDominatesOverDemotedCosineVectorInSelector() {
        Instant now = Instant.parse("2026-12-20T00:00:00Z");
        MemoryEvent assocEvent = event("e-assoc", "数据库选型", EventType.OBSERVATION,
                "星云引擎通过稀疏倒排索引实现毫秒级检索。", List.of("星云引擎"), now);
        MemoryEvent looseVectorDrift = event("e-drift", "天气记录", EventType.OBSERVATION,
                "今天下午杭州西湖边风很大有点冷。", List.of("杭州"), now);

        ContextPackSelector selector = new ContextPackSelector();
        ContextPack pack = selector.select(
                RecallRequest.of("张伟负责的引擎", 5, 1500),
                List.of(new ContextPackSelector.AssociativeCandidate(
                        assocEvent, 0.42, "稀疏联想(快速)：线索「张伟」→ 激活「星云引擎」", List.of("张伟", "星云引擎"))),
                List.of(),
                // 0.62 cosine similarity previously bypassed abstention; now it must be rejected!
                List.of(new ContextPackSelector.VectorCandidate(looseVectorDrift, 0.62)),
                List.of(),
                Map.of()
        );

        assertFalse(pack.abstained());
        assertEquals(1, pack.selectedMemories().size());
        assertEquals("e-assoc", pack.selectedMemories().getFirst().eventId());
        assertEquals(List.of("张伟", "星云引擎"), pack.selectedMemories().getFirst().recallPath());
    }

    @Test
    void queryPrimitivesSupportRelationKindsMultiEntityCuesTagsAndEventTypes(@TempDir Path tempDir) throws IOException {
        JsonlMemoryRepository memoryRepo = new JsonlMemoryRepository(tempDir.resolve("memories.jsonl"));
        JsonlMemoryTimelineRepository timelineRepo = new JsonlMemoryTimelineRepository(tempDir.resolve("timeline"));
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                "prim-ns", memoryRepo, timelineRepo, assocRepo, engine
        );

        Instant t1 = Instant.parse("2026-12-20T01:00:00Z");
        Instant t2 = Instant.parse("2026-12-21T02:00:00Z");
        Instant t3 = Instant.parse("2026-12-22T03:00:00Z");

        MemoryEvent e1 = taggedEvent("e1", "release-plan", EventType.OBSERVATION,
                "原计划周三凌晨完成灰度流量切分。", List.of("灰度流量"), List.of("发布"), t1);
        MemoryEvent e2 = taggedEvent("e2", "incident-override", EventType.CORRECTION,
                "紧急回滚并锁定 Redis 连接数上限。", List.of("紧急回滚", "Redis"), List.of("故障"), t2);
        MemoryEvent e3 = taggedEvent("e3", "cache-tune", EventType.OBSERVATION,
                "Redis 集群调整了淘汰策略为 allkeys-lru。", List.of("Redis", "淘汰策略"), List.of("调优"), t3);

        for (MemoryEvent e : List.of(e1, e2, e3)) {
            memoryRepo.append(e);
            engine.learn(e);
        }
        // Explicitly link e1 -> e2 via CORRECTION relation (no shared CO_OCCUR units!)
        timelineRepo.append(new MemoryEventRelation(
                "rel-c1", "release-plan", "e1", "e2", EventRelationType.CORRECTS, 0.95
        ));
        consolidator.consolidateMinor();

        HybridRecallPipeline pipeline = new HybridRecallPipeline(
                List.of(
                        new AssociativeRetriever(engine, memoryRepo),
                        new InMemoryLexicalRetriever(memoryRepo, new SearchEngine())
                ),
                topics -> Map.of(),
                new ContextPackSelector()
        );

        // 1. Perspective filter: CO_OCCUR only cannot jump across the CORRECTION-only bridge from e1 to e2
        ContextPack coOccurOnly = pipeline.execute(
                RecallRequest.builder()
                        .cue("灰度流量")
                        .mode(RecallMode.FAST)
                        .relationKinds(List.of(Synapse.RELATION_CO_OCCUR))
                        .build(),
                Optional.empty()
        );
        assertEquals(List.of("e1"), coOccurOnly.selectedMemories().stream().map(m -> m.eventId()).toList());

        // 2. Perspective filter: CORRECTION enables jumping e1 -> e2
        ContextPack correctionPerspective = pipeline.execute(
                RecallRequest.builder()
                        .cue("灰度流量")
                        .mode(RecallMode.FAST)
                        .relationKinds(List.of(Synapse.RELATION_CORRECTION))
                        .build(),
                Optional.empty()
        );
        List<String> correctionIds = correctionPerspective.selectedMemories().stream().map(m -> m.eventId()).toList();
        assertTrue(correctionIds.contains("e2"), "CORRECTION perspective should reach e2 from e1");

        // 3. Entity-only multi-cue query (blank natural-language cue) + tag filter
        ContextPack entityAndTag = pipeline.execute(
                RecallRequest.builder()
                        .cue("")
                        .entityCues(List.of("Redis"))
                        .requiredTags(List.of("故障"))
                        .mode(RecallMode.FAST)
                        .build(),
                Optional.empty()
        );
        assertEquals(List.of("e2"), entityAndTag.selectedMemories().stream().map(m -> m.eventId()).toList());

        // 4. EventType hard filter: only CORRECTION
        ContextPack correctionOnly = pipeline.execute(
                RecallRequest.builder()
                        .entityCues(List.of("Redis"))
                        .eventTypes(List.of(EventType.CORRECTION))
                        .mode(RecallMode.DEEP)
                        .build(),
                Optional.empty()
        );
        assertEquals(List.of("e2"), correctionOnly.selectedMemories().stream().map(m -> m.eventId()).toList());
    }

    @Test
    void scaleBenchmarkMaintainsMultiHopRecallZeroHubLeakAndLowLatency(@TempDir Path tempDir) throws IOException {
        JsonlMemoryRepository memoryRepo = new JsonlMemoryRepository(tempDir.resolve("memory.jsonl"));
        JsonlMemoryTimelineRepository timelineRepo = new JsonlMemoryTimelineRepository(tempDir.resolve("timeline"));
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));

        AssociativeBenchmarkRunner runner = new AssociativeBenchmarkRunner();
        AssociativeBenchmarkRunner.BenchmarkConfig config = new AssociativeBenchmarkRunner.BenchmarkConfig(
                1_500, 6, 30, 2, true, 20261231L
        );
        AssociativeBenchmarkRunner.BenchmarkReport report = runner.run(
                "JUnit-JSONL", "bench-unit", memoryRepo, timelineRepo, assocRepo, config
        );

        assertTrue(report.overallRecallAt5() >= 0.90,
                "Expected >= 90% overall multi-hop Recall@5, got: " + report.formatMarkdown());
        assertEquals(0.0, report.hubLeakRate(), 1e-9,
                "Hub leak rate must be strictly 0.0%, got: " + report.formatMarkdown());
        assertEquals(1.0, report.correctionIsolationRate(), 1e-9,
                "CO_OCCUR perspective must stay isolated from CORRECTION-only bridges");
        assertTrue(report.overallP95Ms() < 50.0,
                "Expected P95 latency < 50ms at 1.5K scale, got: " + report.overallP95Ms() + " ms");
    }

    @Test
    void lockFreeAsyncTouchCoalescesAndFlushesCleanly(@TempDir Path tempDir) throws IOException {
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
        Instant now = Instant.parse("2026-12-20T00:00:00Z");

        engine.learn(event("e1", "极光缓存", EventType.OBSERVATION,
                "陈明优化了极光缓存的命中率。", List.of("陈明", "极光缓存"), now));

        // 3 consecutive recalls must NOT block on sync writes; instead they coalesce in pendingTouches
        for (int i = 0; i < 3; i++) {
            List<AssociativeMemoryEngine.AssociativeCandidate> hits =
                    engine.recallCandidates("陈明", 5, AssociativeMemoryEngine.RecallMode.FAST);
            assertFalse(hits.isEmpty());
        }
        assertTrue(engine.pendingTouchCount() > 0, "Expected coalesced pending unit touches before flush");

        int flushed = engine.flushPendingTouches();
        assertTrue(flushed > 0, "Expected flushPendingTouches to write coalesced activation counts");
        assertEquals(0, engine.pendingTouchCount());

        MemoryUnit unit = assocRepo.findUnitsByNormalizedLabels(List.of("陈明")).getFirst();
        assertEquals(3L, unit.activationCount(), "Expected 3 coalesced recalls to add +3 activation_count");
    }

    @Test
    void chineseCompoundNounsArePreservedBySparseUnitEncoder() {
        SparseUnitEncoder encoder = new SparseUnitEncoder();
        Instant now = Instant.parse("2026-12-20T00:00:00Z");
        MemoryEvent e = event("e1", "复盘记录", EventType.OBSERVATION,
                "每日站会与周例会同步了未来规划和要点汇总。", List.of(), now);

        List<String> labels = encoder.encodeRecord(e).stream().map(EncodedUnit::label).toList();
        assertTrue(labels.contains("每日站会"), "Expected 每日站会 to stay intact, got: " + labels);
        assertTrue(labels.contains("周例会同步"), "Expected 周例会同步 to stay intact, got: " + labels);
        assertTrue(labels.contains("未来规划"), "Expected 未来规划 to stay intact, got: " + labels);
        assertTrue(labels.contains("要点汇总"), "Expected 要点汇总 to stay intact, got: " + labels);
        assertFalse(labels.contains("每日站"), "Should not slice 每日站会 at 会");
        assertFalse(labels.contains("周例"), "Should not slice 周例会 at 会");
    }

    @Test
    void autoEscalationReusesResolvedSeedsWithoutDuplicateCueLookup(@TempDir Path tempDir) throws IOException {
        JsonlAssociativeMemoryRepository delegate = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));
        AtomicInteger cueSearchCalls = new AtomicInteger();
        AssociativeMemoryRepository countingRepo = new AssociativeMemoryRepository() {
            @Override public long countEngrams() throws IOException { return delegate.countEngrams(); }
            @Override public AssociativeMemoryStats stats() throws IOException { return delegate.stats(); }
            @Override public List<MemoryUnit> findUnitsByNormalizedLabels(Collection<String> labels) throws IOException { return delegate.findUnitsByNormalizedLabels(labels); }
            @Override public List<MemoryUnit> searchUnitsByCue(String cue, Collection<String> terms, int limit) throws IOException {
                cueSearchCalls.incrementAndGet();
                return delegate.searchUnitsByCue(cue, terms, limit);
            }
            @Override public Map<String, MemoryUnit> findUnitsByIds(Collection<String> ids) throws IOException { return delegate.findUnitsByIds(ids); }
            @Override public List<Synapse> findSynapsesBetween(Collection<String> ids, String kind) throws IOException { return delegate.findSynapsesBetween(ids, kind); }
            @Override public List<Synapse> findOutgoingSynapses(Collection<String> from, Set<String> kinds, double minW, int lim) throws IOException { return delegate.findOutgoingSynapses(from, kinds, minW, lim); }
            @Override public List<ScoredEventId> scoreEngramsByUnits(Map<String, Double> acts, int limit) throws IOException { return delegate.scoreEngramsByUnits(acts, limit); }
            @Override public void upsertIncremental(List<MemoryUnit> u, List<Synapse> s, List<EngramPosting> p) throws IOException { delegate.upsertIncremental(u, s, p); }
            @Override public void deletePostingsForEvent(String eventId) throws IOException { delegate.deletePostingsForEvent(eventId); }
            @Override public void replaceAll(List<MemoryUnit> u, List<Synapse> s, List<EngramPosting> p) throws IOException { delegate.replaceAll(u, s, p); }
            @Override public void touchActivatedUnits(Collection<String> ids, Instant at) throws IOException { delegate.touchActivatedUnits(ids, at); }
            @Override public CompactionState loadCompactionState() throws IOException { return delegate.loadCompactionState(); }
            @Override public void saveCompactionState(CompactionState state) throws IOException { delegate.saveCompactionState(state); }
            @Override public List<MemoryUnit> loadAllUnits() throws IOException { return delegate.loadAllUnits(); }
            @Override public List<Synapse> loadAllSynapses() throws IOException { return delegate.loadAllSynapses(); }
            @Override public Map<String, List<EngramPosting>> findPostingsByEventIds(Collection<String> ids) throws IOException { return delegate.findPostingsByEventIds(ids); }
            @Override public int pruneDeletedEventPostings(Set<String> ids) throws IOException { return delegate.pruneDeletedEventPostings(ids); }
            @Override public int pruneHubAndWeakSynapses(Set<String> hubs, double minW, int cap) throws IOException { return delegate.pruneHubAndWeakSynapses(hubs, minW, cap); }
            @Override public boolean compactStorage() throws IOException { return delegate.compactStorage(); }
        };

        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(countingRepo, new SparseUnitEncoder());
        Instant now = Instant.parse("2026-12-20T00:00:00Z");
        engine.learn(event("e1", "链A", EventType.OBSERVATION, "SeedAlpha 关联 BridgeBeta", List.of("SeedAlpha", "BridgeBeta"), now));
        engine.learn(event("e2", "链B", EventType.OBSERVATION, "BridgeBeta 关联 MidGamma", List.of("BridgeBeta", "MidGamma"), now.plusSeconds(10)));
        engine.learn(event("e3", "链C", EventType.OBSERVATION, "MidGamma 关联 LeafDelta", List.of("MidGamma", "LeafDelta"), now.plusSeconds(20)));

        // topK=5 forces FAST -> DEEP escalation, yet searchUnitsByCue must be invoked only ONCE
        List<AssociativeMemoryEngine.AssociativeCandidate> hits =
                engine.recallCandidatesAuto("SeedAlpha", List.of(), 5, 10, Set.of());
        assertEquals(1, cueSearchCalls.get(), "AUTO escalation must reuse resolved seeds instead of re-querying cue units");
        assertTrue(hits.stream().anyMatch(c -> c.eventId().equals("e3")), "Expected DEEP escalation to reach 3-hop event e3");
    }

    private static MemoryEvent event(
            String id,
            String topic,
            EventType type,
            String content,
            List<String> entities,
            Instant learnedAt
    ) {
        return taggedEvent(id, topic, type, content, entities, List.of(), learnedAt);
    }

    private static MemoryEvent taggedEvent(
            String id,
            String topic,
            EventType type,
            String content,
            List<String> entities,
            List<String> tags,
            Instant learnedAt
    ) {
        return new MemoryEvent(
                id, topic, type, content, content, tags, entities, "", "", "",
                List.of(), TemporalRange.point(learnedAt, TemporalPrecision.EXACT, "", 0.9),
                learnedAt, "user", 0.9, false
        );
    }
}
