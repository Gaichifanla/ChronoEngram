package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.application.DefaultMemoryService;
import com.jinjin.memory.application.MemoryIndexer;
import com.jinjin.memory.application.MemoryTimelineIndexer;
import com.jinjin.memory.application.TopicKeyResolver;
import com.jinjin.memory.domain.AddMemoryRequest;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.MemoryLayer;
import com.jinjin.memory.domain.MemoryLink;
import com.jinjin.memory.domain.MemoryLinkType;
import com.jinjin.memory.domain.MemoryNode;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.associative.AssociativeConsolidator;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
import com.jinjin.memory.infrastructure.associative.SparseUnitEncoder;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository.EngramPosting;
import com.jinjin.memory.infrastructure.persistence.BenchmarkQuestionWriter;
import com.jinjin.memory.infrastructure.persistence.MemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;
import com.jinjin.memory.infrastructure.recall.AssociativeRetriever;
import com.jinjin.memory.infrastructure.recall.HybridRecallPipeline;
import com.jinjin.memory.infrastructure.recall.PgTemporalRetriever;
import com.jinjin.memory.infrastructure.recall.PgTrigramRetriever;
import com.jinjin.memory.infrastructure.search.ContextPackSelector;
import com.jinjin.memory.infrastructure.search.HierarchicalRecallEngine;
import com.jinjin.memory.infrastructure.search.SearchEngine;
import com.jinjin.memory.infrastructure.semantic.SemanticEnricher;
import com.jinjin.memory.infrastructure.temporal.EventTemporalParser;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end fault-injection, cross-process DB atomic idempotency, stale-snapshot delete exclusion,
 * partial graph write recovery, legacy V1/V2 -> V3 upgrade migration, and crash-recovery integration
 * tests against a real PostgreSQL 16 (+ pgvector + pg_trgm) database.
 * Automatically skipped when no PostgreSQL instance is configured via CHRONO_TEST_PG_URL.
 */
class PostgresFaultRecoveryIntegrationTest {

    private record PgEnv(String url, String user, String password) {
    }

    private static PgEnv requirePostgres() {
        String pgUrl = System.getenv("CHRONO_TEST_PG_URL");
        Assumptions.assumeTrue(pgUrl != null && !pgUrl.isBlank(),
                "Skipping real PostgreSQL integration test (set CHRONO_TEST_PG_URL to run)");
        String pgUser = Optional.ofNullable(System.getenv("CHRONO_TEST_PG_USER")).filter(s -> !s.isBlank()).orElse("postgres");
        String pgPass = Optional.ofNullable(System.getenv("CHRONO_TEST_PG_PASSWORD")).orElse("");
        Assumptions.assumeTrue(canConnect(pgUrl, pgUser, pgPass),
                "Skipping real PostgreSQL integration test (PostgreSQL unreachable at " + pgUrl + ")");
        return new PgEnv(pgUrl, pgUser, pgPass);
    }

    @Test
    void postgresFaultRecoveryIdempotencyDeleteAndCrashRecovery(@TempDir Path tempDir) throws Exception {
        PgEnv env = requirePostgres();
        String ns = "pg-it-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig config = new PostgresConfig(env.url(), env.user(), env.password(), ns, "it-user", "it-agent", 10, true);

        try (HikariDataSource ds = PostgresDataSourceFactory.create(config)) {
            PostgresMemoryRepository memoryRepo = new PostgresMemoryRepository(ds, config);
            PostgresMemoryGraphRepository rawGraphRepo = new PostgresMemoryGraphRepository(ds, config);
            PostgresMemoryTimelineRepository rawTimelineRepo = new PostgresMemoryTimelineRepository(ds, config);
            PostgresAssociativeMemoryRepository assocRepo = new PostgresAssociativeMemoryRepository(ds, config);

            AtomicBoolean failTimeline = new AtomicBoolean(false);
            AtomicBoolean failGraph = new AtomicBoolean(false);
            AtomicBoolean failAssociative = new AtomicBoolean(false);

            MemoryGraphRepository faultGraphRepo = new MemoryGraphRepository() {
                @Override public Optional<MemoryNode> findNodeByLayerAndLabel(String layer, String label) throws IOException {
                    return rawGraphRepo.findNodeByLayerAndLabel(layer, label);
                }
                @Override public void appendNode(MemoryNode node) throws IOException { appendNodes(List.of(node)); }
                @Override public void appendNodes(List<MemoryNode> nodes) throws IOException {
                    if (failGraph.get()) throw new IOException("Injected PG graph fault");
                    rawGraphRepo.appendNodes(nodes);
                }
                @Override public void appendLink(MemoryLink link) throws IOException { appendLinks(List.of(link)); }
                @Override public void appendLinks(List<MemoryLink> links) throws IOException {
                    if (failGraph.get()) throw new IOException("Injected PG graph link fault");
                    rawGraphRepo.appendLinks(links);
                }
                @Override public void appendNodesAndLinks(List<MemoryNode> nodes, List<MemoryLink> links) throws IOException {
                    if (failGraph.get()) throw new IOException("Injected PG atomic graph fault");
                    rawGraphRepo.appendNodesAndLinks(nodes, links);
                }
                @Override public List<MemoryNode> loadNodes() throws IOException { return rawGraphRepo.loadNodes(); }
                @Override public List<MemoryLink> loadLinks() throws IOException { return rawGraphRepo.loadLinks(); }
                @Override public void clear() throws IOException { rawGraphRepo.clear(); }
                @Override public Set<String> findExistingTraceIds(Collection<String> ids) throws IOException {
                    return rawGraphRepo.findExistingTraceIds(ids);
                }
                @Override public Set<String> findCompleteTraceIds(Collection<String> ids) throws IOException {
                    return rawGraphRepo.findCompleteTraceIds(ids);
                }
                @Override public Map<String, MemoryNode> findNodesByLayerAndLabels(Map<MemoryLayer, Set<String>> map) throws IOException {
                    return rawGraphRepo.findNodesByLayerAndLabels(map);
                }
                @Override public void deleteTraceNode(String eventId) throws IOException { rawGraphRepo.deleteTraceNode(eventId); }
            };

            MemoryTimelineRepository faultTimelineRepo = new MemoryTimelineRepository() {
                @Override public List<MemoryEventRelation> loadRelations() throws IOException { return rawTimelineRepo.loadRelations(); }
                @Override public void append(MemoryEventRelation relation) throws IOException {
                    if (failTimeline.get()) throw new IOException("Injected PG timeline fault");
                    rawTimelineRepo.append(relation);
                }
                @Override public void replaceAll(List<MemoryEventRelation> relations) throws IOException {
                    rawTimelineRepo.replaceAll(relations);
                }
                @Override public void deleteRelationsForEvent(String eventId) throws IOException {
                    rawTimelineRepo.deleteRelationsForEvent(eventId);
                }
            };

            AssociativeMemoryEngine assocEngine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder()) {
                @Override
                public void learn(MemoryEvent record) throws IOException {
                    if (failAssociative.get()) throw new IOException("Injected PG associative fault");
                    super.learn(record);
                }
            };

            MemoryIndexer indexer = new MemoryIndexer(faultGraphRepo);
            HierarchicalRecallEngine recallEngine = new HierarchicalRecallEngine(rawGraphRepo);
            AssociativeConsolidator consolidator = new AssociativeConsolidator(
                    ns, memoryRepo, rawTimelineRepo, assocRepo, assocEngine, indexer, recallEngine::invalidate
            );

            HybridRecallPipeline pipeline = new HybridRecallPipeline(
                    List.of(
                            new AssociativeRetriever(assocEngine, memoryRepo),
                            new PgTrigramRetriever(memoryRepo),
                            new PgTemporalRetriever(memoryRepo)
                    ),
                    topics -> {
                        Map<String, List<MemoryEvent>> map = new LinkedHashMap<>();
                        for (String topic : topics) {
                            map.put(topic, memoryRepo.findByTopicKey(topic));
                        }
                        return map;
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
                    new BenchmarkQuestionWriter(tempDir.resolve("bench.jsonl")),
                    new SemanticEnricher(Optional.empty()),
                    Optional.empty(),
                    new SearchEngine(),
                    recallEngine,
                    assocEngine,
                    consolidator,
                    pipeline,
                    null,
                    true
            );

            // 1. Seed base event cleanly
            service.add(new AddMemoryRequest(
                    "极光网关计划周五升级。", "极光网关升级", EventType.OBSERVATION, List.of("极光网关"), "pg-it"
            ));

            // 2. Fail ALL 3 derived indexes on write #2
            failTimeline.set(true);
            failGraph.set(true);
            failAssociative.set(true);
            MemoryEvent e2 = service.add(new AddMemoryRequest(
                    "更正：极光网关升级改期到下周二凌晨并启用金丝雀回滚。",
                    "极光网关升级", EventType.CORRECTION, List.of("极光网关", "金丝雀回滚"), "pg-it"
            ));
            assertEquals(1, service.pendingIndexRepairCount());

            // 3. Recover faults and race external background consolidator + foreground repair concurrently
            failTimeline.set(false);
            failGraph.set(false);
            failAssociative.set(false);

            AssociativeConsolidator externalWorker = new AssociativeConsolidator(
                    ns, memoryRepo, rawTimelineRepo, assocRepo, assocEngine, indexer, recallEngine::invalidate
            );
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<?> f1 = pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    externalWorker.consolidateMinor();
                    return null;
                });
                Future<?> f2 = pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    service.repairPendingIndexes();
                    return null;
                });
                ready.await();
                start.countDown();
                f1.get();
                f2.get();
            }

            service.repairPendingIndexes();
            assertEquals(0, service.pendingIndexRepairCount());
            assertEquals(1, rawTimelineRepo.loadRelations().size(), "PG unique edge constraint must keep relation count at 1");
            assertEquals(2L, assocRepo.countEngrams(), "PG associative engram count must remain 2");
            List<MemoryUnit> canary = assocRepo.findUnitsByNormalizedLabels(List.of("金丝雀回滚"));
            assertEquals(1, canary.size());
            assertEquals(1L, canary.getFirst().occurrenceCount(), "PG unit occurrenceCount must remain 1");
            assertEquals(1, rawGraphRepo.findCompleteTraceIds(List.of(e2.id())).size());

            // 4. Hard crash recovery on PostgreSQL + orphaned partial TRACE node recovery (P0-3)
            Instant c1Time = Instant.now().plusSeconds(10);
            Instant c2Time = c1Time.plusSeconds(10);
            String c1Id = "pg-crash-1-" + ns;
            String c2Id = "pg-crash-2-" + ns;
            MemoryEvent c1 = new MemoryEvent(
                    c1Id, "支付路由切换", EventType.OBSERVATION, "支付路由切换",
                    "支付路由准备切到双活机房。", List.of(), List.of("支付路由"),
                    "", "", "", List.of(),
                    TemporalRange.point(c1Time, TemporalPrecision.EXACT, "", 0.9),
                    c1Time, "pg-it", 0.9, false
            );
            MemoryEvent c2 = new MemoryEvent(
                    c2Id, "支付路由切换", EventType.CORRECTION, "更正支付路由切换",
                    "更正：支付路由切换改为分批灰度。", List.of(), List.of("支付路由", "分批灰度"),
                    "", "", "", List.of(),
                    TemporalRange.point(c2Time, TemporalPrecision.EXACT, "", 0.9),
                    c2Time, "pg-it", 0.95, false
            );
            memoryRepo.appendAll(List.of(c1, c2));

            // Inject an orphaned partial TRACE node for c2 with ZERO links (simulates legacy/partial state)
            rawGraphRepo.appendNode(new MemoryNode(
                    c2Id, MemoryLayer.TRACE, c2.title(), c2.title(), c2.content(),
                    List.of("支付路由"), c2.entities(), 1.0, 0, c2Time, c2Time, c2Time, 1
            ));
            assertTrue(rawGraphRepo.findExistingTraceIds(List.of(c2Id)).contains(c2Id));
            assertTrue(rawGraphRepo.findCompleteTraceIds(List.of(c2Id)).isEmpty(),
                    "Orphaned TRACE node with 0 links must not be reported complete");

            externalWorker.consolidateMinor();
            assertTrue(assocRepo.hasEngram(c1Id) && assocRepo.hasEngram(c2Id));
            assertEquals(Set.of(c1Id, c2Id), rawGraphRepo.findCompleteTraceIds(List.of(c1Id, c2Id)),
                    "Consolidator must heal missing links on orphaned TRACE node and recover c1");
            assertTrue(rawTimelineRepo.loadRelations().stream().anyMatch(r ->
                    r.fromEventId().equals(c1Id) && r.toEventId().equals(c2Id) && r.type() == EventRelationType.CORRECTS));

            ContextPack pack = service.selectContext(RecallRequest.of("分批灰度", 5, 1500));
            assertFalse(pack.abstained());
            assertEquals(c2Id, pack.selectedMemories().getFirst().eventId());
        }
    }

    @Test
    void crossProcessAtomicIdempotencyAndStaleSnapshotDeleteExclusionInPostgres() throws Exception {
        PgEnv env = requirePostgres();
        String ns = "pg-xproc-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig config = new PostgresConfig(env.url(), env.user(), env.password(), ns, "it-user", "it-agent", 10, true);

        try (HikariDataSource ds = PostgresDataSourceFactory.create(config)) {
            PostgresMemoryRepository memoryRepo = new PostgresMemoryRepository(ds, config);
            // Two completely separate repository instances simulating two independent JVM processes (bypassing JVM locks!)
            PostgresAssociativeMemoryRepository processARepo = new PostgresAssociativeMemoryRepository(ds, config);
            PostgresAssociativeMemoryRepository processBRepo = new PostgresAssociativeMemoryRepository(ds, config);
            PostgresMemoryGraphRepository processBGraphRepo = new PostgresMemoryGraphRepository(ds, config);
            PostgresMemoryTimelineRepository processBTimelineRepo = new PostgresMemoryTimelineRepository(ds, config);

            // P0-1: Two separate processes race directly at DB layer (bypassing JVM EventLockRegistry) on the exact same eventId
            Instant now = Instant.now();
            String raceEventId = "xproc-race-" + ns;
            MemoryEvent raceEvent = new MemoryEvent(
                    raceEventId, "跨进程幂等", EventType.OBSERVATION, "跨进程幂等",
                    "量子网关节点启动自检。", List.of(), List.of("量子网关", "节点自检"),
                    "", "", "", List.of(),
                    TemporalRange.point(now, TemporalPrecision.EXACT, "", 0.9),
                    now, "xproc", 0.9, false
            );
            memoryRepo.append(raceEvent);

            List<MemoryUnit> unitsA = List.of(
                    new MemoryUnit("uA-1-" + ns, MemoryUnitType.ENTITY, "量子网关", 1, 0, 0.5, now, now),
                    new MemoryUnit("uA-2-" + ns, MemoryUnitType.ENTITY, "节点自检", 1, 0, 0.5, now, now)
            );
            List<Synapse> synA = List.of(
                    new Synapse("uA-1-" + ns, "uA-2-" + ns, Synapse.RELATION_CO_OCCUR, 0.6, 1, now)
            );
            List<EngramPosting> postA = List.of(
                    new EngramPosting("uA-1-" + ns, raceEventId, 1.0, 1.414),
                    new EngramPosting("uA-2-" + ns, raceEventId, 1.0, 1.414)
            );

            List<MemoryUnit> unitsB = List.of(
                    new MemoryUnit("uB-1-" + ns, MemoryUnitType.ENTITY, "量子网关", 1, 0, 0.5, now, now),
                    new MemoryUnit("uB-2-" + ns, MemoryUnitType.ENTITY, "节点自检", 1, 0, 0.5, now, now)
            );
            List<Synapse> synB = List.of(
                    new Synapse("uB-1-" + ns, "uB-2-" + ns, Synapse.RELATION_CO_OCCUR, 0.6, 1, now)
            );
            List<EngramPosting> postB = List.of(
                    new EngramPosting("uB-1-" + ns, raceEventId, 1.0, 1.414),
                    new EngramPosting("uB-2-" + ns, raceEventId, 1.0, 1.414)
            );

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            boolean wonA;
            boolean wonB;
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<Boolean> fa = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return processARepo.upsertIncrementalForEvent(raceEventId, unitsA, synA, postA);
                });
                Future<Boolean> fb = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return processBRepo.upsertIncrementalForEvent(raceEventId, unitsB, synB, postB);
                });
                ready.await();
                go.countDown();
                wonA = fa.get();
                wonB = fb.get();
            }

            assertTrue(wonA ^ wonB, "Exactly one process must win the DB-level assoc_indexed_events claim");
            assertEquals(1L, processARepo.countEngrams(), "engram_count must be strictly 1 across 2 racing processes");
            List<MemoryUnit> units = processARepo.findUnitsByNormalizedLabels(List.of("量子网关"));
            assertEquals(1, units.size());
            assertEquals(1L, units.getFirst().occurrenceCount(), "unit doc_freq must be strictly 1 (never 2)");

            // P0-2: Cross-process stale-snapshot delete exclusion at DB layer (FOR SHARE lock on memory_events)
            String deletedId = "xproc-del-" + ns;
            MemoryEvent deletedEvent = new MemoryEvent(
                    deletedId, "跨进程幂等", EventType.UPDATE, "临时机密",
                    "即将被删除的机密信息。", List.of(), List.of("机密标签"),
                    "", "", "", List.of(),
                    TemporalRange.point(now.plusSeconds(2), TemporalPrecision.EXACT, "", 0.9),
                    now.plusSeconds(2), "xproc", 0.9, false
            );
            memoryRepo.append(deletedEvent);

            // Process A soft-deletes the event BEFORE Process B commits its stale snapshot writes
            assertTrue(memoryRepo.softDelete(deletedId));

            // Process B attempts to write associative, graph, AND timeline rows using its stale snapshot
            boolean wroteAssoc = processBRepo.upsertIncrementalForEvent(
                    deletedId,
                    List.of(new MemoryUnit("uDel-" + ns, MemoryUnitType.ENTITY, "机密标签", 1, 0, 0.5, now, now)),
                    List.of(),
                    List.of(new EngramPosting("uDel-" + ns, deletedId, 1.0, 1.0))
            );
            assertFalse(wroteAssoc, "FOR SHARE check must reject associative write for soft-deleted event");
            assertFalse(processBRepo.hasEngram(deletedId));
            assertEquals(1L, processBRepo.countEngrams(), "engram_count must remain 1");

            MemoryNode staleTrace = new MemoryNode(
                    deletedId, MemoryLayer.TRACE, "临时机密", "临时机密", "即将被删除的机密信息。",
                    List.of("机密标签"), List.of("机密标签"), 1.0, 0, now, now, now, 1
            );
            MemoryNode concept = new MemoryNode(
                    "cDel-" + ns, MemoryLayer.CONCEPT, "机密标签", "机密标签", "",
                    List.of("机密标签"), List.of(), 0.8, 0, now, now, now, 1
            );
            MemoryLink staleLink = new MemoryLink(
                    "lDel-" + ns, deletedId, concept.id(), MemoryLinkType.DERIVED_FROM, 1.0, 0.9, now, now
            );
            processBGraphRepo.appendNodesAndLinks(List.of(staleTrace, concept), List.of(staleLink));
            assertTrue(processBGraphRepo.findExistingTraceIds(List.of(deletedId)).isEmpty(),
                    "FOR SHARE check must reject TRACE node creation for soft-deleted event");
            assertTrue(processBGraphRepo.loadLinks().stream().noneMatch(l -> l.fromNodeId().equals(deletedId)),
                    "FOR SHARE check must reject DERIVED_FROM link creation for soft-deleted event");

            processBTimelineRepo.append(new MemoryEventRelation(
                    "rel-del-" + ns, "跨进程幂等", raceEventId, deletedId, EventRelationType.UPDATES, 0.9
            ));
            assertTrue(processBTimelineRepo.loadRelations().stream().noneMatch(r -> r.toEventId().equals(deletedId)),
                    "FOR SHARE check must reject timeline relation creation for soft-deleted event");
        }
    }

    @Test
    void rebuildDuringConcurrentDeleteNeverResurrectsAssociativeIndex() throws Exception {
        PgEnv env = requirePostgres();
        String ns = "pg-rebuild-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig config = new PostgresConfig(env.url(), env.user(), env.password(), ns, "it-user", "it-agent", 8, true);

        try (HikariDataSource ds = PostgresDataSourceFactory.create(config)) {
            PostgresMemoryRepository memoryRepo = new PostgresMemoryRepository(ds, config);
            PostgresAssociativeMemoryRepository assocRepo = new PostgresAssociativeMemoryRepository(ds, config);
            AssociativeMemoryEngine assocEngine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());

            Instant now = Instant.now();
            String delId = "rebuild-del-" + ns;
            MemoryEvent e1 = new MemoryEvent(
                    delId, "重建遗忘测试", EventType.OBSERVATION, "敏感记录",
                    "星尘网关密钥需要在重建前彻底销毁。", List.of(), List.of("星尘网关", "销毁密钥"),
                    "", "", "", List.of(),
                    TemporalRange.point(now, TemporalPrecision.EXACT, "", 0.9),
                    now, "pg-it", 0.9, false
            );
            memoryRepo.append(e1);
            assocEngine.learn(e1);
            assertTrue(assocRepo.hasEngram(delId));

            // Take stale snapshot BEFORE delete, then delete inside rebuild's ProgressListener right before replaceAll()!
            List<MemoryEvent> staleSnapshot = memoryRepo.load();
            assocEngine.rebuild(staleSnapshot, (done, total) -> {
                try {
                    assertTrue(memoryRepo.softDelete(delId));
                    assocEngine.forgetEvent(delId);
                } catch (IOException ex) {
                    throw new RuntimeException(ex);
                }
            });

            // Verify rebuild NEVER resurrected postings, claim marker, units, or engram_count
            assertTrue(memoryRepo.findByIds(List.of(delId)).isEmpty());
            assertFalse(assocRepo.hasEngram(delId), "Full rebuild must not resurrect deleted event postings");
            assertTrue(assocRepo.findPostingsByEventIds(List.of(delId)).isEmpty());
            assertEquals(0L, assocRepo.countEngrams(), "engram_count must be 0 after rebuilding deleted-only corpus");
            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT COUNT(*) FROM assoc_indexed_events WHERE namespace = ? AND event_id = ?")) {
                ps.setString(1, ns);
                ps.setString(2, delId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1), "assoc_indexed_events claim marker must remain 0");
                }
            }
        }
    }

    @Test
    void corruptedPostingsWithRemainingClaimMarkerHealWithoutDoubleCounting() throws Exception {
        PgEnv env = requirePostgres();
        String ns = "pg-corrupt-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig config = new PostgresConfig(env.url(), env.user(), env.password(), ns, "it-user", "it-agent", 8, true);

        try (HikariDataSource ds = PostgresDataSourceFactory.create(config)) {
            PostgresMemoryRepository memoryRepo = new PostgresMemoryRepository(ds, config);
            PostgresMemoryTimelineRepository timelineRepo = new PostgresMemoryTimelineRepository(ds, config);
            PostgresAssociativeMemoryRepository assocRepo = new PostgresAssociativeMemoryRepository(ds, config);
            AssociativeMemoryEngine assocEngine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
            AssociativeConsolidator consolidator = new AssociativeConsolidator(
                    ns, memoryRepo, timelineRepo, assocRepo, assocEngine
            );

            Instant now = Instant.now();
            String eventId = "corrupt-post-" + ns;
            MemoryEvent e1 = new MemoryEvent(
                    eventId, "倒排损坏测试", EventType.OBSERVATION, "倒排损坏测试",
                    "玄武存储节点完成磁盘校验。", List.of(), List.of("玄武存储", "磁盘校验"),
                    "", "", "", List.of(),
                    TemporalRange.point(now, TemporalPrecision.EXACT, "", 0.9),
                    now, "pg-it", 0.95, false
            );
            memoryRepo.append(e1);
            assocEngine.learn(e1);
            consolidator.consolidateMinor(); // Advance watermark past e1!

            int originalPostings = assocRepo.findPostingsByEventIds(List.of(eventId))
                    .getOrDefault(eventId, List.of()).size();
            assertTrue(originalPostings >= 2, "Expected multiple postings initially");
            assertEquals(1L, assocRepo.countEngrams());

            // Corrupt DB: delete ALL assoc_engram_postings rows while KEEPING assoc_indexed_events claim marker!
            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "DELETE FROM assoc_engram_postings WHERE namespace = ? AND event_id = ?")) {
                ps.setString(1, config.scope().derivedNamespace());
                ps.setString(2, eventId);
                assertEquals(originalPostings, ps.executeUpdate());
            }
            assertFalse(assocRepo.hasEngram(eventId), "hasEngram must return false when real postings are missing");
            assertEquals(List.of(eventId), assocRepo.findClaimedEventsMissingPostings(10));

            // Run Minor and Smart Major consolidation: MUST restore ALL postings WITHOUT double-counting doc_freq or engram_count!
            var minorReport = consolidator.consolidateMinor();
            assertEquals(1, minorReport.backfilledEvents(), "Minor consolidation must genuinely repair the missing postings");
            consolidator.consolidateSmart(true);

            int restoredPostings = assocRepo.findPostingsByEventIds(List.of(eventId))
                    .getOrDefault(eventId, List.of()).size();
            assertEquals(originalPostings, restoredPostings, "All corrupted postings must be completely restored");
            assertTrue(assocRepo.hasEngram(eventId));
            assertEquals(1L, assocRepo.countEngrams(), "Repair must NOT double-increment engram_count");
            List<MemoryUnit> units = assocRepo.findUnitsByNormalizedLabels(List.of("玄武存储"));
            assertEquals(1, units.size());
            assertEquals(1L, units.getFirst().occurrenceCount(),
                    "Repair of missing postings must NOT double-increment unit doc_freq");
        }
    }

    @Test
    void crossInstanceConcurrentGraphIndexingProducesZeroDuplicateSemanticNodesAndHealsPartialLinkDamage() throws Exception {
        PgEnv env = requirePostgres();
        String ns = "pg-graph-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig config = new PostgresConfig(env.url(), env.user(), env.password(), ns, "it-user", "it-agent", 10, true);

        try (HikariDataSource ds = PostgresDataSourceFactory.create(config)) {
            PostgresMemoryRepository memoryRepo = new PostgresMemoryRepository(ds, config);
            PostgresMemoryTimelineRepository timelineRepo = new PostgresMemoryTimelineRepository(ds, config);
            PostgresAssociativeMemoryRepository assocRepo = new PostgresAssociativeMemoryRepository(ds, config);
            AssociativeMemoryEngine assocEngine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());

            // Two independent MemoryIndexer + PostgresMemoryGraphRepository instances simulating two separate JVMs
            PostgresMemoryGraphRepository repoA = new PostgresMemoryGraphRepository(ds, config);
            PostgresMemoryGraphRepository repoB = new PostgresMemoryGraphRepository(ds, config);
            MemoryIndexer indexerA = new MemoryIndexer(repoA);
            MemoryIndexer indexerB = new MemoryIndexer(repoB);

            Instant now = Instant.now();
            String eventId = "graph-race-" + ns;
            MemoryEvent e1 = new MemoryEvent(
                    eventId, "机房巡检", EventType.OBSERVATION, "今天完成巡检。",
                    "今天完成巡检。", List.of(), List.of("甲机房", "乙机房"),
                    "", "", "", List.of(),
                    TemporalRange.point(now, TemporalPrecision.EXACT, "", 0.9),
                    now, "pg-it", 0.95, false
            );
            memoryRepo.append(e1);

            // P1-2: Race two independent MemoryIndexer instances on the same brand-new event concurrently!
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<?> fa = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    indexerA.index(e1);
                    return null;
                });
                Future<?> fb = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    indexerB.index(e1);
                    return null;
                });
                ready.await();
                go.countDown();
                fa.get();
                fb.get();
            }

            List<MemoryNode> nodesAfterRace = repoA.loadNodes();
            List<MemoryLink> linksAfterRace = repoA.loadLinks();
            // Exactly 5 nodes: TRACE + SCHEMA(生活) + THEME(未分类) + CONCEPT(甲机房) + CONCEPT(乙机房)
            assertEquals(5, nodesAfterRace.size(),
                    "Cross-instance concurrent graph indexing must produce exactly 5 nodes (zero duplicate semantic nodes)");
            // Exactly 5 links: theme->schema, concept->theme, trace->甲机房, 甲机房->乙机房, trace->乙机房
            assertEquals(5, linksAfterRace.size(),
                    "Cross-instance concurrent graph indexing must produce exactly 5 links");
            assertEquals(2, repoA.countOutgoingDerivedLinks(List.of(eventId)).getOrDefault(eventId, 0));

            // Advance watermark cleanly
            AssociativeConsolidator consolidator = new AssociativeConsolidator(
                    config.scope().derivedNamespace(), memoryRepo, timelineRepo, assocRepo, assocEngine, indexerA, null
            );
            consolidator.consolidateMinor();

            // Section 4.1: Delete ONLY 1 of the 2 outgoing DERIVED_FROM links (partial graph edge corruption!)
            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "DELETE FROM memory_graph_links WHERE id = ("
                                 + "  SELECT id FROM memory_graph_links "
                                 + "  WHERE namespace = ? AND from_node_id = ? AND link_type = 'DERIVED_FROM' "
                                 + "  ORDER BY id ASC LIMIT 1"
                                 + ")")) {
                ps.setString(1, config.scope().derivedNamespace());
                ps.setString(2, eventId);
                assertEquals(1, ps.executeUpdate());
            }
            assertEquals(1, repoA.countOutgoingDerivedLinks(List.of(eventId)).getOrDefault(eventId, 0),
                    "Exactly 1 DERIVED_FROM link should remain after partial damage");

            // Minor / Smart Major consolidation MUST detect partial link damage (1 < 2) and restore the missing link!
            consolidator.consolidateSmart(true);
            assertEquals(2, repoA.countOutgoingDerivedLinks(List.of(eventId)).getOrDefault(eventId, 0),
                    "Partial graph link damage (1 of 2 links deleted) must be automatically healed back to 2");
            assertEquals(5, repoA.loadNodes().size(), "Healing partial link damage must not duplicate nodes");
            assertEquals(5, repoA.loadLinks().size(), "Healing partial link damage must restore exact 5 links");
        }
    }

    @Test
    void legacyDatabaseWithDuplicateEdgesAndSemanticNodesUpgradesCleanlyViaV3AndV4Migrations() throws Exception {
        PgEnv env = requirePostgres();
        String ns = "pg-mig-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig config = new PostgresConfig(env.url(), env.user(), env.password(), ns, "default", "default", 4, false);

        try (HikariDataSource ds = PostgresDataSourceFactory.create(config)) {
            // Simulate a legacy V1 + V2 database (no chrono_schema_migrations, no V3/V4 unique indexes)
            try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS chrono_schema_migrations");
                st.execute("DROP INDEX IF EXISTS uq_memory_event_relations_edge");
                st.execute("DROP INDEX IF EXISTS uq_memory_graph_links_edge");
                st.execute("DROP INDEX IF EXISTS uq_memory_graph_semantic_node");
                st.execute("DROP TABLE IF EXISTS assoc_indexed_events");
                for (String ddl : PostgresDataSourceFactory.splitSqlStatements(
                        PostgresDataSourceFactory.loadSchemaSql("/db/V1__init_schema.sql"))) {
                    st.execute(ddl);
                }
                for (String ddl : PostgresDataSourceFactory.splitSqlStatements(
                        PostgresDataSourceFactory.loadSchemaSql("/db/V2__associative_schema.sql"))) {
                    st.execute(ddl);
                }

                // Insert 2 active events + 2 duplicate timeline relations + 2 duplicate semantic CONCEPT nodes + links
                String e1 = "mig-e1-" + ns;
                String e2 = "mig-e2-" + ns;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO memory_events (id, namespace, topic_key, content, occurred_start, occurred_end, learned_at) "
                                + "VALUES (?, ?, 'mig-topic', 'legacy content', NOW(), NOW(), NOW()) ON CONFLICT (id) DO NOTHING")) {
                    ps.setString(1, e1);
                    ps.setString(2, ns);
                    ps.executeUpdate();
                    ps.setString(1, e2);
                    ps.setString(2, ns);
                    ps.executeUpdate();
                }

                st.execute("INSERT INTO memory_event_relations (id, namespace, topic_key, from_event_id, to_event_id, relation_type, confidence) "
                        + "VALUES ('dup-rel-1-" + ns + "', '" + ns + "', 'mig-topic', '" + e1 + "', '" + e2 + "', 'CORRECTS', 0.8), "
                        + "('dup-rel-2-" + ns + "', '" + ns + "', 'mig-topic', '" + e1 + "', '" + e2 + "', 'CORRECTS', 0.95)");

                // Duplicate semantic CONCEPT nodes ("甲机房") created under legacy schema, both linked from e1
                String c1 = "dup-c1-" + ns;
                String c2 = "dup-c2-" + ns;
                st.execute("INSERT INTO memory_graph_nodes (id, namespace, layer, label, created_at, updated_at, last_activated_at) "
                        + "VALUES ('" + c1 + "', '" + ns + "', 'CONCEPT', '甲机房', NOW() - INTERVAL '1 minute', NOW(), NOW()), "
                        + "('" + c2 + "', '" + ns + "', 'CONCEPT', '甲机房', NOW(), NOW(), NOW())");

                st.execute("INSERT INTO memory_graph_links (id, namespace, from_node_id, to_node_id, link_type, weight, confidence, created_at, updated_at) "
                        + "VALUES ('dup-lnk-1-" + ns + "', '" + ns + "', '" + e1 + "', '" + c1 + "', 'DERIVED_FROM', 0.5, 0.8, NOW(), NOW()), "
                        + "('dup-lnk-2-" + ns + "', '" + ns + "', '" + e1 + "', '" + c1 + "', 'DERIVED_FROM', 0.7, 0.85, NOW(), NOW()), "
                        + "('dup-lnk-3-" + ns + "', '" + ns + "', '" + e1 + "', '" + c2 + "', 'DERIVED_FROM', 1.0, 0.9, NOW(), NOW())");

                String unitId = "mig-u-" + ns;
                st.execute("INSERT INTO assoc_units (id, namespace, unit_type, label, normalized_label, doc_freq) "
                        + "VALUES ('" + unitId + "', '" + ns + "', 'ENTITY', '旧版词', '旧版词', 1)");
                st.execute("INSERT INTO assoc_engram_postings (namespace, unit_id, event_id, strength, engram_norm) "
                        + "VALUES ('" + ns + "', '" + unitId + "', '" + e1 + "', 1.0, 1.0)");
            }

            // Run versioned schema initialization twice: 1st applies V1..V4, 2nd skips all applied versions cleanly
            assertDoesNotThrow(() -> PostgresDataSourceFactory.initializeSchema(ds),
                    "Upgrading legacy DB with duplicate edges and duplicate semantic nodes must succeed via V3+V4");
            assertDoesNotThrow(() -> PostgresDataSourceFactory.initializeSchema(ds),
                    "Repeated initializeSchema must be a version-tracked no-op");

            PostgresMemoryTimelineRepository timelineRepo = new PostgresMemoryTimelineRepository(ds, config);
            PostgresMemoryGraphRepository graphRepo = new PostgresMemoryGraphRepository(ds, config);
            PostgresAssociativeMemoryRepository assocRepo = new PostgresAssociativeMemoryRepository(ds, config);

            List<MemoryEventRelation> rels = timelineRepo.loadRelations();
            assertEquals(1, rels.size(), "Duplicate legacy timeline relations must be deduplicated to 1");
            assertEquals(0.95, rels.getFirst().confidence(), 1e-6);

            List<MemoryNode> nodes = graphRepo.loadNodes();
            assertEquals(1, nodes.size(), "Duplicate legacy CONCEPT:甲机房 nodes must be merged into 1 canonical node");
            assertEquals("dup-c1-" + ns, nodes.getFirst().id(), "Earliest semantic node must be kept as canonical");

            List<MemoryLink> links = graphRepo.loadLinks();
            assertEquals(1, links.size(), "All 3 links across merged semantic nodes must collapse into 1 canonical link");
            assertEquals("dup-c1-" + ns, links.getFirst().toNodeId());
            assertEquals(1.0, links.getFirst().weight(), 1e-6, "Highest weight must be preserved when merging links");

            assertTrue(assocRepo.hasEngram("mig-e1-" + ns),
                    "V3 migration must backfill assoc_indexed_events from existing V2 postings");

            // Verify all 5 migration versions are recorded in chrono_schema_migrations
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM chrono_schema_migrations")) {
                assertTrue(rs.next());
                assertEquals(5, rs.getInt(1), "All 5 migration versions (V1..V5) must be recorded");
            }
        }
    }

    @Test
    void multiUserSharedNamespaceRebuildIsolatesUserBAndCatchesUpUserA(@TempDir Path tempDir) throws Exception {
        PgEnv env = requirePostgres();
        String sharedNs = "work-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig configA = new PostgresConfig(env.url(), env.user(), env.password(), sharedNs, "userA", "agent1", 8, true);
        PostgresConfig configB = new PostgresConfig(env.url(), env.user(), env.password(), sharedNs, "userB", "agent1", 8, false);

        try (HikariDataSource ds = PostgresDataSourceFactory.create(configA)) {
            PostgresMemoryRepository repoA = new PostgresMemoryRepository(ds, configA);
            PostgresAssociativeMemoryRepository assocRepoA = new PostgresAssociativeMemoryRepository(ds, configA);
            AssociativeMemoryEngine assocEngineA = new AssociativeMemoryEngine(assocRepoA, new SparseUnitEncoder());
            PostgresMemoryGraphRepository graphRepoA = new PostgresMemoryGraphRepository(ds, configA);
            PostgresMemoryTimelineRepository timelineRepoA = new PostgresMemoryTimelineRepository(ds, configA);
            AssociativeConsolidator consolidatorA = new AssociativeConsolidator(
                    configA.scope().derivedNamespace(), repoA, timelineRepoA, assocRepoA, assocEngineA
            );
            HybridRecallPipeline pipelineA = new HybridRecallPipeline(
                    List.of(new AssociativeRetriever(assocEngineA, repoA), new PgTrigramRetriever(repoA)),
                    topics -> Map.of(),
                    new ContextPackSelector()
            );
            DefaultMemoryService serviceA = new DefaultMemoryService(
                    repoA, graphRepoA, new MemoryIndexer(graphRepoA), new MemoryTimelineIndexer(timelineRepoA),
                    new EventTemporalParser(ZoneId.of("Asia/Shanghai")), new TopicKeyResolver(),
                    new BenchmarkQuestionWriter(tempDir.resolve("bench-a.jsonl")), new SemanticEnricher(Optional.empty()),
                    Optional.empty(), new SearchEngine(), new HierarchicalRecallEngine(graphRepoA),
                    assocEngineA, consolidatorA, pipelineA, null, true
            );

            PostgresMemoryRepository repoB = new PostgresMemoryRepository(ds, configB);
            PostgresAssociativeMemoryRepository assocRepoB = new PostgresAssociativeMemoryRepository(ds, configB);
            AssociativeMemoryEngine assocEngineB = new AssociativeMemoryEngine(assocRepoB, new SparseUnitEncoder());

            // Seed User A (A1) and User B (B1) in the EXACT SAME namespace "work"
            MemoryEvent a1 = serviceA.add(new AddMemoryRequest(
                    "用户A的星云数据库部署完成。", "星云部署", EventType.OBSERVATION, List.of("星云数据库"), "userA"
            ));
            Instant now = Instant.now();
            MemoryEvent b1 = new MemoryEvent(
                    "userB-ev-" + sharedNs, "北极星巡检", EventType.OBSERVATION, "北极星巡检",
                    "用户B完成北极星集群巡检。", List.of(), List.of("北极星集群"),
                    "", "", "", List.of(),
                    TemporalRange.point(now, TemporalPrecision.EXACT, "", 0.9),
                    now, "userB", 0.95, false
            );
            repoB.append(b1);
            assocEngineB.learn(b1);

            assertTrue(assocRepoA.hasEngram(a1.id()));
            assertTrue(assocRepoB.hasEngram(b1.id()));

            // User A executes full rebuildAssociativeMemory()
            serviceA.rebuildAssociativeMemory();

            // User A's index is intact AND User B's index in the same namespace MUST remain completely untouched!
            assertTrue(assocRepoA.hasEngram(a1.id()), "User A's A1 must remain indexed after User A rebuild");
            assertEquals(1L, assocRepoA.countEngrams());
            assertTrue(assocRepoB.hasEngram(b1.id()), "User A's rebuild must NEVER wipe User B's associative index");
            assertEquals(1L, assocRepoB.countEngrams());
            assertFalse(assocRepoB.findPostingsByEventIds(List.of(b1.id())).isEmpty(),
                    "User B's postings must remain intact after User A's rebuild");
        }
    }

    @Test
    void rebuildDuringConcurrentDeleteRecomputesExactSynapseCoCounts() throws Exception {
        PgEnv env = requirePostgres();
        String ns = "pg-syncount-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig config = new PostgresConfig(env.url(), env.user(), env.password(), ns, "it-user", "it-agent", 8, true);

        try (HikariDataSource ds = PostgresDataSourceFactory.create(config)) {
            PostgresMemoryRepository memoryRepo = new PostgresMemoryRepository(ds, config);
            PostgresAssociativeMemoryRepository assocRepo = new PostgresAssociativeMemoryRepository(ds, config);
            AssociativeMemoryEngine assocEngine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());

            Instant now = Instant.now();
            MemoryEvent e1 = new MemoryEvent(
                    "syn-e1-" + ns, "网关压测", EventType.OBSERVATION, "网关压测1",
                    "玄冰网关配合青龙缓存完成压测。", List.of(), List.of("玄冰网关", "青龙缓存"),
                    "", "", "", List.of(),
                    TemporalRange.point(now, TemporalPrecision.EXACT, "", 0.9),
                    now, "pg-it", 0.95, false
            );
            MemoryEvent e2 = new MemoryEvent(
                    "syn-e2-" + ns, "网关压测", EventType.OBSERVATION, "网关压测2",
                    "玄冰网关配合青龙缓存再次复测。", List.of(), List.of("玄冰网关", "青龙缓存"),
                    "", "", "", List.of(),
                    TemporalRange.point(now.plusSeconds(10), TemporalPrecision.EXACT, "", 0.9),
                    now.plusSeconds(10), "pg-it", 0.95, false
            );
            memoryRepo.appendAll(List.of(e1, e2));
            assocEngine.learn(List.of(e1, e2));

            // Take stale 2-event snapshot, then soft-delete e2 inside rebuild ProgressListener before replaceAll()
            List<MemoryEvent> staleSnapshot = memoryRepo.load();
            AtomicBoolean deletedOnce = new AtomicBoolean(false);
            assocEngine.rebuild(staleSnapshot, (done, total) -> {
                if (deletedOnce.compareAndSet(false, true)) {
                    try {
                        assertTrue(memoryRepo.softDelete(e2.id()));
                    } catch (IOException ex) {
                        throw new RuntimeException(ex);
                    }
                }
            });

            // Verify both unit doc_freq AND synapse co_count equal 1 (identical to a clean 1-event rebuild!)
            assertEquals(1L, assocRepo.countEngrams());
            List<MemoryUnit> units = assocRepo.loadAllUnits();
            assertFalse(units.isEmpty());
            for (MemoryUnit u : units) {
                assertEquals(1L, u.occurrenceCount(), "Every remaining unit doc_freq must be 1, unit=" + u.label());
            }
            List<Synapse> synapses = assocRepo.loadAllSynapses();
            assertFalse(synapses.isEmpty(), "Remaining event must still have local CO_OCCUR synapses");
            for (Synapse s : synapses) {
                assertEquals(1L, s.coActivationCount(),
                        "Every remaining synapse co_count must be recomputed to 1 (never stale 2)");
            }
        }
    }

    @Test
    void partialPostingDamageHealsAutomaticallyWithoutDoubleCounting() throws Exception {
        PgEnv env = requirePostgres();
        String ns = "pg-partial-post-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig config = new PostgresConfig(env.url(), env.user(), env.password(), ns, "it-user", "it-agent", 8, true);

        try (HikariDataSource ds = PostgresDataSourceFactory.create(config)) {
            PostgresMemoryRepository memoryRepo = new PostgresMemoryRepository(ds, config);
            PostgresMemoryTimelineRepository timelineRepo = new PostgresMemoryTimelineRepository(ds, config);
            PostgresAssociativeMemoryRepository assocRepo = new PostgresAssociativeMemoryRepository(ds, config);
            AssociativeMemoryEngine assocEngine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
            AssociativeConsolidator consolidator = new AssociativeConsolidator(
                    config.scope().derivedNamespace(), memoryRepo, timelineRepo, assocRepo, assocEngine
            );

            Instant now = Instant.now();
            String eventId = "partial-post-" + ns;
            MemoryEvent e1 = new MemoryEvent(
                    eventId, "部分倒排测试", EventType.OBSERVATION, "部分倒排测试",
                    "白虎引擎连接朱雀集群与青龙网关。", List.of(), List.of("白虎引擎", "朱雀集群", "青龙网关"),
                    "", "", "", List.of(),
                    TemporalRange.point(now, TemporalPrecision.EXACT, "", 0.9),
                    now, "pg-it", 0.95, false
            );
            memoryRepo.append(e1);
            assocEngine.learn(e1);
            consolidator.consolidateMinor();

            int initialPostings = assocRepo.findPostingsByEventIds(List.of(eventId))
                    .getOrDefault(eventId, List.of()).size();
            assertTrue(initialPostings >= 3, "Expected at least 3 postings initially, got " + initialPostings);

            // Delete ONLY 1 posting row (leaving initialPostings - 1 rows intact)
            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "DELETE FROM assoc_engram_postings WHERE ctid = ("
                                 + "  SELECT ctid FROM assoc_engram_postings "
                                 + "  WHERE namespace = ? AND event_id = ? LIMIT 1"
                                 + ")")) {
                ps.setString(1, config.scope().derivedNamespace());
                ps.setString(2, eventId);
                assertEquals(1, ps.executeUpdate());
            }

            // Partial damage MUST be detected by hasEngram() and findClaimedEventsMissingPostings()
            assertFalse(assocRepo.hasEngram(eventId),
                    "hasEngram must return false when actual posting count < expected_posting_count");
            assertEquals(List.of(eventId), assocRepo.findClaimedEventsMissingPostings(10));

            // Minor + Smart Major consolidation must restore ALL postings without double-counting
            var report = consolidator.consolidateMinor();
            assertEquals(1, report.backfilledEvents());
            consolidator.consolidateSmart(true);

            int restoredPostings = assocRepo.findPostingsByEventIds(List.of(eventId))
                    .getOrDefault(eventId, List.of()).size();
            assertEquals(initialPostings, restoredPostings,
                    "Partial posting damage must heal back to exact initial posting count");
            assertTrue(assocRepo.hasEngram(eventId));
            assertEquals(1L, assocRepo.countEngrams());
            List<MemoryUnit> units = assocRepo.findUnitsByNormalizedLabels(List.of("白虎引擎"));
            assertEquals(1, units.size());
            assertEquals(1L, units.getFirst().occurrenceCount(),
                    "Healing partial posting damage must NOT double-increment unit doc_freq");
        }
    }

    private static boolean canConnect(String url, String user, String pass) {
        try (Connection conn = DriverManager.getConnection(url, user, pass)) {
            return conn.isValid(2);
        } catch (SQLException e) {
            return false;
        }
    }
}
