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
import com.jinjin.memory.domain.MemoryNode;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.associative.AssociativeConsolidator;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
import com.jinjin.memory.infrastructure.associative.SparseUnitEncoder;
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
import java.sql.SQLException;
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
 * End-to-end fault-injection, idempotency, concurrency, delete non-resurrection, and crash-recovery
 * integration test against a real PostgreSQL 16 (+ pgvector + pg_trgm) database.
 * Automatically skipped when no PostgreSQL instance is configured via CHRONO_TEST_PG_URL.
 */
class PostgresFaultRecoveryIntegrationTest {

    @Test
    void postgresFaultRecoveryIdempotencyDeleteAndCrashRecovery(@TempDir Path tempDir) throws Exception {
        String pgUrl = System.getenv("CHRONO_TEST_PG_URL");
        Assumptions.assumeTrue(pgUrl != null && !pgUrl.isBlank(),
                "Skipping real PostgreSQL integration test (set CHRONO_TEST_PG_URL to run)");

        String pgUser = Optional.ofNullable(System.getenv("CHRONO_TEST_PG_USER")).filter(s -> !s.isBlank()).orElse("postgres");
        String pgPass = Optional.ofNullable(System.getenv("CHRONO_TEST_PG_PASSWORD")).orElse("");
        Assumptions.assumeTrue(canConnect(pgUrl, pgUser, pgPass),
                "Skipping real PostgreSQL integration test (PostgreSQL unreachable at " + pgUrl + ")");

        String ns = "pg-it-" + UUID.randomUUID().toString().substring(0, 8);
        PostgresConfig config = new PostgresConfig(pgUrl, pgUser, pgPass, ns, "it-user", "it-agent", 8, true);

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
                @Override public List<MemoryNode> loadNodes() throws IOException { return rawGraphRepo.loadNodes(); }
                @Override public List<MemoryLink> loadLinks() throws IOException { return rawGraphRepo.loadLinks(); }
                @Override public void clear() throws IOException { rawGraphRepo.clear(); }
                @Override public Set<String> findExistingTraceIds(Collection<String> ids) throws IOException {
                    return rawGraphRepo.findExistingTraceIds(ids);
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

            // Re-run foreground repair again to prove repeated execution is strictly idempotent in PostgreSQL
            service.repairPendingIndexes();
            assertEquals(0, service.pendingIndexRepairCount());
            assertEquals(1, rawTimelineRepo.loadRelations().size(), "PG unique edge constraint must keep relation count at 1");
            assertEquals(2L, assocRepo.countEngrams(), "PG associative engram count must remain 2");
            List<MemoryUnit> canary = assocRepo.findUnitsByNormalizedLabels(List.of("金丝雀回滚"));
            assertEquals(1, canary.size());
            assertEquals(1L, canary.getFirst().occurrenceCount(), "PG unit occurrenceCount must remain 1");
            assertEquals(1, rawGraphRepo.findExistingTraceIds(List.of(e2.id())).size());

            // 4. Delete before repair: never resurrects in PostgreSQL
            failTimeline.set(true);
            failGraph.set(true);
            failAssociative.set(true);
            MemoryEvent e3 = service.add(new AddMemoryRequest(
                    "极光网关临时启用影子流量演练。", "极光网关升级", EventType.UPDATE, List.of("极光网关", "影子流量"), "pg-it"
            ));
            assertEquals(1, service.pendingIndexRepairCount());
            failTimeline.set(false);
            failGraph.set(false);
            failAssociative.set(false);

            assertTrue(memoryRepo.softDelete(e3.id()));
            service.repairPendingIndexes();
            externalWorker.consolidateMinor();
            assertEquals(0, service.pendingIndexRepairCount());
            assertFalse(assocRepo.hasEngram(e3.id()), "Deleted event must not resurrect in PG associative store");
            assertTrue(rawGraphRepo.findExistingTraceIds(List.of(e3.id())).isEmpty(),
                    "Deleted event must not resurrect in PG graph store");
            assertTrue(rawTimelineRepo.loadRelations().stream().noneMatch(r -> r.toEventId().equals(e3.id())),
                    "Deleted event must not resurrect in PG timeline relations");

            // 5. Hard crash recovery on PostgreSQL: write directly to memory_events, recover all 3 derived indexes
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

            externalWorker.consolidateMinor();
            assertTrue(assocRepo.hasEngram(c1Id) && assocRepo.hasEngram(c2Id));
            assertEquals(Set.of(c1Id, c2Id), rawGraphRepo.findExistingTraceIds(List.of(c1Id, c2Id)));
            assertTrue(rawTimelineRepo.loadRelations().stream().anyMatch(r ->
                    r.fromEventId().equals(c1Id) && r.toEventId().equals(c2Id) && r.type() == EventRelationType.CORRECTS));

            ContextPack pack = service.selectContext(RecallRequest.of("分批灰度", 5, 1500));
            assertFalse(pack.abstained());
            assertEquals(c2Id, pack.selectedMemories().getFirst().eventId());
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
