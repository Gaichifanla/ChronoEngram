package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.CompactionState;
import com.jinjin.memory.domain.ConsolidationReport;
import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.persistence.JsonlAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryTimelineRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AssociativeConsolidatorTest {

    @Test
    void minorConsolidationWeavesTemporalSynapsesAcrossSameTopicEvents(@TempDir Path tempDir) throws IOException {
        JsonlMemoryRepository memRepo = new JsonlMemoryRepository(tempDir.resolve("memories.jsonl"));
        JsonlMemoryTimelineRepository timelineRepo = new JsonlMemoryTimelineRepository(tempDir.resolve("timeline"));
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                "test-ns", memRepo, timelineRepo, assocRepo, engine
        );

        Instant t1 = Instant.parse("2026-12-20T01:00:00Z");
        Instant t2 = Instant.parse("2026-12-21T02:00:00Z");

        // Two sequential events in the same topic sharing zero literal terms in content/entities
        MemoryEvent e1 = event("e1", "gateway-release", EventType.OBSERVATION,
                "完成了蓝绿部署流量切分脚本。", List.of("蓝绿部署"), t1);
        MemoryEvent e2 = event("e2", "gateway-release", EventType.OBSERVATION,
                "监控报警后触发紧急回滚至旧镜像。", List.of("紧急回滚"), t2);

        memRepo.append(e1);
        engine.learn(e1);
        memRepo.append(e2);
        engine.learn(e2);

        // Run Minor Consolidation (LSM incremental compaction)
        ConsolidationReport report = consolidator.consolidateMinor();
        assertFalse(report.major());
        assertEquals(2, report.scannedEvents());
        assertTrue(report.temporalSynapsesUpserted() > 0, "Expected TEMPORAL synapses between sequential topic events");
        assertEquals(t2, report.newWatermark());

        // Now querying e1's unique concept "蓝绿部署" spreads via TEMPORAL synapse to e2 ("紧急回滚")!
        List<AssociativeMemoryEngine.AssociativeCandidate> hits =
                engine.recallCandidates("蓝绿部署", 5, AssociativeMemoryEngine.RecallMode.FAST);
        List<String> ids = hits.stream().map(AssociativeMemoryEngine.AssociativeCandidate::eventId).toList();
        assertTrue(ids.contains("e1"), "Should recall direct event e1");
        assertTrue(ids.contains("e2"), "Should recall temporally linked e2 via consolidated TEMPORAL synapse");

        // Watermark idempotency: running Minor again with no new writes scans 0 events
        ConsolidationReport secondRun = consolidator.consolidateMinor();
        assertEquals(0, secondRun.scannedEvents());
        assertEquals(t2, secondRun.newWatermark());
    }

    @Test
    void minorConsolidationWeavesCorrectionSynapsesFromOldToRevisedEvent(@TempDir Path tempDir) throws IOException {
        JsonlMemoryRepository memRepo = new JsonlMemoryRepository(tempDir.resolve("memories.jsonl"));
        JsonlMemoryTimelineRepository timelineRepo = new JsonlMemoryTimelineRepository(tempDir.resolve("timeline"));
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                "test-ns", memRepo, timelineRepo, assocRepo, engine
        );

        Instant t1 = Instant.parse("2026-12-20T01:00:00Z");
        Instant t2 = Instant.parse("2026-12-20T05:00:00Z");

        MemoryEvent oldObs = event("e-old", "launch-window", EventType.OBSERVATION,
                "原计划周三凌晨窗口上线。", List.of("周三凌晨"), t1);
        MemoryEvent correction = event("e-new", "launch-window", EventType.CORRECTION,
                "改为周五深夜灰度窗口执行。", List.of("周五深夜"), t2);

        memRepo.append(oldObs);
        engine.learn(oldObs);
        memRepo.append(correction);
        engine.learn(correction);
        timelineRepo.append(new MemoryEventRelation(
                "rel-1", "launch-window", "e-old", "e-new", EventRelationType.CORRECTS, 0.95
        ));

        ConsolidationReport report = consolidator.consolidateMinor();
        assertTrue(report.correctionSynapsesUpserted() > 0, "Expected CORRECTION synapses linking old -> revised");

        // Querying using old outdated phrase "周三凌晨" hops via CORRECTION synapse to "周五深夜" (e-new)
        List<AssociativeMemoryEngine.AssociativeCandidate> hits =
                engine.recallCandidates("周三凌晨", 5, AssociativeMemoryEngine.RecallMode.FAST);
        List<String> ids = hits.stream().map(AssociativeMemoryEngine.AssociativeCandidate::eventId).toList();
        assertTrue(ids.contains("e-new"), "Querying outdated term should associatively reach the CORRECTION event");
    }

    @Test
    void majorCompactionStripsHubSynapsesPrunesOrphansAndCompactsJsonlLogs(@TempDir Path tempDir) throws IOException {
        Path assocDir = tempDir.resolve("associative");
        JsonlMemoryRepository memRepo = new JsonlMemoryRepository(tempDir.resolve("memories.jsonl"));
        JsonlMemoryTimelineRepository timelineRepo = new JsonlMemoryTimelineRepository(tempDir.resolve("timeline"));
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(assocDir);
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                "test-ns", memRepo, timelineRepo, assocRepo, engine
        );

        Instant base = Instant.parse("2026-12-20T00:00:00Z");

        // Seed 35 events containing "常规周会" — early events created synapses before it crossed the Hub threshold!
        for (int i = 0; i < 35; i++) {
            MemoryEvent e = event("g" + i, "topic-" + i, EventType.OBSERVATION,
                    "常规周会讨论了独立事项" + i + "号方案。", List.of("常规周会", "事项" + i), base.plusSeconds(i));
            memRepo.append(e);
            engine.learn(e);
        }

        // Add an event that gets soft-deleted ONLY in memRepo (simulating an orphan posting in associative index)
        MemoryEvent orphan = event("e-orphan", "orphan-topic", EventType.OBSERVATION,
                "临时测试草稿稍后删除。", List.of("临时草稿"), base.plusSeconds(100));
        memRepo.append(orphan);
        engine.learn(orphan);
        memRepo.softDelete("e-orphan");

        long unitsLinesBefore = Files.readAllLines(assocDir.resolve("units.jsonl")).size();

        // Run Major Compaction
        ConsolidationReport majorReport = consolidator.consolidateMajor();
        assertTrue(majorReport.major());
        assertTrue(majorReport.orphanPostingsRemoved() > 0, "Major compaction must purge orphan postings of deleted events");
        assertTrue(majorReport.prunedSynapses() > 0, "Major compaction must strip synapses from newly-grown Hub units");
        assertTrue(majorReport.storageCompacted(), "Major compaction must compact append-only JSONL logs");

        long unitsLinesAfter = Files.readAllLines(assocDir.resolve("units.jsonl")).size();
        assertTrue(unitsLinesAfter < unitsLinesBefore,
                "Compacted units.jsonl (" + unitsLinesAfter + ") must be smaller than append-only log (" + unitsLinesBefore + ")");

        // Verify hub unit "常规周会" has ZERO synapses left, yet its postings still exist (lossless!)
        MemoryUnit hubUnit = assocRepo.findUnitsByNormalizedLabels(List.of("常规周会")).getFirst();
        List<Synapse> hubEdges = assocRepo.findOutgoingSynapses(List.of(hubUnit.id()), Set.of(), 0.0, 100);
        assertTrue(hubEdges.isEmpty(), "All outgoing synapses on Hub unit must be stripped after Major compaction");
        assertEquals(35, assocRepo.countEngrams(), "Orphan event removed; 35 active events remain lossless");

        CompactionState state = assocRepo.loadCompactionState();
        assertNotNull(state.lastMajorAt());
        assertEquals(1L, state.runsCount());
    }

    @Test
    void backgroundSchedulerRunsMinorAndMajorCyclesAsynchronously(@TempDir Path tempDir) throws Exception {
        JsonlMemoryRepository memRepo = new JsonlMemoryRepository(tempDir.resolve("memories.jsonl"));
        JsonlMemoryTimelineRepository timelineRepo = new JsonlMemoryTimelineRepository(tempDir.resolve("timeline"));
        JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                "bg-ns", memRepo, timelineRepo, assocRepo, engine
        );

        Instant t1 = Instant.parse("2026-12-25T01:00:00Z");
        Instant t2 = Instant.parse("2026-12-25T02:00:00Z");
        // Write only to memRepo (without calling engine.learn) to verify background backfill + compaction
        memRepo.append(event("b1", "bg-topic", EventType.OBSERVATION, "后台压测启动了流量回放。", List.of("流量回放"), t1));
        memRepo.append(event("b2", "bg-topic", EventType.OBSERVATION, "指标显示 P99 延迟稳定在 12ms。", List.of("P99延迟"), t2));

        try (ConsolidationScheduler scheduler = new ConsolidationScheduler(
                () -> List.of(consolidator), 60L, 2
        )) {
            scheduler.start();
            long deadline = System.currentTimeMillis() + 3000L;
            while (scheduler.completedCycles() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(40L);
            }
            assertTrue(scheduler.completedCycles() >= 2, "Scheduler should execute at least 2 cycles (Minor + Major)");
        }

        CompactionState state = assocRepo.loadCompactionState();
        assertEquals(t2, state.lastProcessedLearnedAt());
        assertNotNull(state.lastMajorAt(), "Second cycle should have promoted to Major Compaction");
        assertEquals(2, assocRepo.countEngrams(), "Background consolidator should have backfilled both events");
    }

    private static MemoryEvent event(
            String id,
            String topic,
            EventType type,
            String content,
            List<String> entities,
            Instant learnedAt
    ) {
        return new MemoryEvent(
                id, topic, type, content, content, List.of(), entities, "", "", "",
                List.of(), TemporalRange.point(learnedAt, TemporalPrecision.EXACT, "", 0.9),
                learnedAt, "user", 0.9, false
        );
    }
}
