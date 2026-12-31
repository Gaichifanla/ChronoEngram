package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.ConsolidationReport;
import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine.AssociativeCandidate;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine.RecallMode;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Reproducible large-scale benchmark runner for the sparse associative memory engine.
 * Works identically against both JSONL and PostgreSQL 16 (recursive CTE) storage backends.
 */
public class AssociativeBenchmarkRunner {
    private static final String HUB_PHRASE_A = "每日例会";
    private static final String HUB_PHRASE_B = "常规同步";

    public record BenchmarkConfig(
            int totalEvents,
            int chainsPerCategory,
            int incrementalWrites,
            int queryRepeats,
            boolean runMajorCompaction,
            long seed
    ) {
        public static BenchmarkConfig defaultScale(int totalEvents) {
            int chains = Math.max(5, Math.min(20, totalEvents / 250));
            int inc = Math.max(20, Math.min(200, totalEvents / 50));
            int repeats = totalEvents >= 50_000 ? 3 : 4;
            return new BenchmarkConfig(totalEvents, chains, inc, repeats, true, 20261231L);
        }
    }

    public record CategoryMetrics(
            String category,
            int queryCount,
            double recallAt1,
            double recallAt5,
            double mrr,
            double avgMs,
            double p50Ms,
            double p95Ms,
            double p99Ms
    ) {
    }

    public record BenchmarkReport(
            String backendName,
            int totalEvents,
            long unitCount,
            long synapseCount,
            long engramCount,
            long usedHeapMb,
            long bulkPersistMs,
            long bulkIndexMs,
            double bulkIndexEps,
            double incrementalAvgMs,
            double incrementalP95Ms,
            long minorConsolidationMs,
            int wovenTemporal,
            int wovenCorrection,
            long majorConsolidationMs,
            int majorPrunedSynapses,
            double overallRecallAt1,
            double overallRecallAt5,
            double overallMrr,
            double overallP50Ms,
            double overallP95Ms,
            double overallP99Ms,
            double hubLeakRate,
            double correctionIsolationRate,
            List<CategoryMetrics> categories
    ) {
        public String formatMarkdown() {
            StringBuilder sb = new StringBuilder();
            sb.append("=== ChronoEngram Sparse Associative Benchmark (").append(backendName).append(") ===\n");
            sb.append(String.format(Locale.ROOT,
                    "Scale: %,d events | Units: %,d | Synapses: %,d | Engrams: %,d | Heap: %d MB%n",
                    totalEvents, unitCount, synapseCount, engramCount, usedHeapMb));
            sb.append(String.format(Locale.ROOT,
                    "Write & Index: eventPersist=%,d ms | bulkRebuild=%,d ms (%,.0f events/s) | live learn() avg=%.2f ms, P95=%.2f ms%n",
                    bulkPersistMs, bulkIndexMs, bulkIndexEps, incrementalAvgMs, incrementalP95Ms));
            sb.append(String.format(Locale.ROOT,
                    "Consolidation: Minor=%,d ms (TEMPORAL=%d, CORRECTION=%d) | Major=%,d ms (pruned=%,d)%n",
                    minorConsolidationMs, wovenTemporal, wovenCorrection, majorConsolidationMs, majorPrunedSynapses));
            sb.append(String.format(Locale.ROOT,
                    "Overall Recall: R@1=%.1f%% | R@5=%.1f%% | MRR=%.3f | P50=%.2f ms | P95=%.2f ms | P99=%.2f ms%n",
                    overallRecallAt1 * 100.0, overallRecallAt5 * 100.0, overallMrr,
                    overallP50Ms, overallP95Ms, overallP99Ms));
            sb.append(String.format(Locale.ROOT,
                    "Safety Guards: HubLeakRate=%.2f%% (target 0.00%%) | CorrectionPerspectiveIsolation=%.1f%%%n",
                    hubLeakRate * 100.0, correctionIsolationRate * 100.0));
            sb.append("\nCategory Breakdown:\n");
            sb.append(String.format(Locale.ROOT,
                    "%-18s %6s %8s %8s %7s %8s %8s %8s%n",
                    "Category", "Queries", "R@1", "R@5", "MRR", "P50(ms)", "P95(ms)", "P99(ms)"));
            for (CategoryMetrics m : categories) {
                sb.append(String.format(Locale.ROOT,
                        "%-18s %6d %7.1f%% %7.1f%% %7.3f %8.2f %8.2f %8.2f%n",
                        m.category(), m.queryCount(),
                        m.recallAt1() * 100.0, m.recallAt5() * 100.0, m.mrr(),
                        m.p50Ms(), m.p95Ms(), m.p99Ms()));
            }
            return sb.toString();
        }
    }

    private record GoldenQuery(
            String category,
            String query,
            List<String> explicitEntities,
            RecallMode mode,
            Set<String> relationKinds,
            String expectedEventId,
            String forbiddenEventId
    ) {
    }

    private record GeneratedDataset(
            List<MemoryEvent> events,
            List<MemoryEventRelation> relations,
            List<GoldenQuery> queries,
            Set<String> hubDistractorIds,
            Instant baselineWatermark
    ) {
    }

    public BenchmarkReport run(
            String backendName,
            String namespace,
            MemoryRepository memoryRepository,
            MemoryTimelineRepository timelineRepository,
            AssociativeMemoryRepository associativeRepository,
            BenchmarkConfig config
    ) throws IOException {
        SparseUnitEncoder encoder = new SparseUnitEncoder();
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(associativeRepository, encoder);
        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                namespace,
                memoryRepository,
                timelineRepository,
                associativeRepository,
                engine,
                Math.max(500, config.chainsPerCategory() * 10)
        );

        GeneratedDataset dataset = generateDataset(config);

        // 1. Persist events & relations (needed by PostgreSQL FK + Consolidator)
        long tPersistStart = System.nanoTime();
        memoryRepository.appendAll(dataset.events());
        if (!dataset.relations().isEmpty()) {
            timelineRepository.replaceAll(dataset.relations());
        }
        long bulkPersistMs = (System.nanoTime() - tPersistStart) / 1_000_000L;

        // 2. Bulk build sparse associative index
        long tRebuildStart = System.nanoTime();
        engine.rebuild(dataset.events(), null);
        long bulkIndexMs = Math.max(1L, (System.nanoTime() - tRebuildStart) / 1_000_000L);
        double bulkIndexEps = dataset.events().size() * 1000.0 / bulkIndexMs;

        // Establish baseline watermark right before golden chains so Minor Consolidation processes the golden delta + live writes
        associativeRepository.saveCompactionState(new com.jinjin.memory.domain.CompactionState(
                dataset.baselineWatermark(),
                Instant.now(),
                null,
                0L
        ));

        // 3. Measure live O(1) incremental foreground learn() latency AFTER the corpus is populated
        List<Double> incrementalLatenciesMs = new ArrayList<>(config.incrementalWrites());
        Instant baseNow = Instant.parse("2026-06-01T00:00:00Z");
        for (int i = 0; i < config.incrementalWrites(); i++) {
            Instant ts = baseNow.plus(i + 1L, ChronoUnit.SECONDS);
            MemoryEvent incEvent = new MemoryEvent(
                    "bench-inc-" + i,
                    "inc-topic-" + (i % 40),
                    EventType.OBSERVATION,
                    "增量事件-" + i,
                    "增量节点IncNode" + i + " 关联组件CompX" + (i % 50) + " 在常规巡检中记录延迟指标",
                    List.of("inc-bench"),
                    List.of("IncNode" + i, "CompX" + (i % 50)),
                    "工作",
                    "性能观测",
                    "IncConcept" + (i % 60),
                    List.of(),
                    TemporalRange.point(ts, TemporalPrecision.EXACT, "bench", 0.95),
                    ts,
                    "benchmark",
                    0.95,
                    false
            );
            memoryRepository.append(incEvent);
            long t0 = System.nanoTime();
            engine.learn(incEvent);
            incrementalLatenciesMs.add((System.nanoTime() - t0) / 1_000_000.0);
        }

        // 4. Minor Consolidation (weaves cross-event TEMPORAL and CORRECTION synapses)
        long tMinorStart = System.nanoTime();
        ConsolidationReport minorReport = consolidator.consolidateMinor();
        long minorMs = (System.nanoTime() - tMinorStart) / 1_000_000L;

        // 5. Major Consolidation (global weight recalibration + Hub pruning + fan-out capping)
        long majorMs = 0L;
        int majorPruned = 0;
        if (config.runMajorCompaction()) {
            long tMajorStart = System.nanoTime();
            ConsolidationReport majorReport = consolidator.consolidateMajor();
            majorMs = (System.nanoTime() - tMajorStart) / 1_000_000L;
            majorPruned = majorReport.prunedSynapses();
        }

        // 6. Warm-up JVM & DB buffer pool / prepared plans
        for (int w = 0; w < Math.min(12, dataset.queries().size()); w++) {
            GoldenQuery q = dataset.queries().get(w);
            engine.recallCandidates(q.query(), q.explicitEntities(), 8, q.mode(), q.relationKinds());
        }

        // 7. Timed query evaluation across all golden categories
        Map<String, List<Double>> latByCat = new LinkedHashMap<>();
        Map<String, int[]> hitsByCat = new LinkedHashMap<>(); // [total, r1, r5]
        Map<String, Double> mrrSumByCat = new LinkedHashMap<>();

        List<Double> allLatencies = new ArrayList<>();
        int totalQueries = 0;
        int totalR1 = 0;
        int totalR5 = 0;
        double totalMrr = 0.0;
        int hubLeakQueries = 0;
        int hubCheckedQueries = 0;
        int isolationChecks = 0;
        int isolationPasses = 0;

        for (int rep = 0; rep < Math.max(1, config.queryRepeats()); rep++) {
            for (GoldenQuery q : dataset.queries()) {
                long t0 = System.nanoTime();
                List<AssociativeCandidate> candidates = engine.recallCandidates(
                        q.query(), q.explicitEntities(), 8, q.mode(), q.relationKinds()
                );
                double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;

                if ("CORRECTION_ISOLATION".equals(q.category())) {
                    isolationChecks++;
                    boolean leaked = candidates.stream().anyMatch(c -> q.forbiddenEventId().equals(c.eventId()));
                    if (!leaked) {
                        isolationPasses++;
                    }
                    continue;
                }

                allLatencies.add(elapsedMs);
                latByCat.computeIfAbsent(q.category(), ignored -> new ArrayList<>()).add(elapsedMs);
                int[] counts = hitsByCat.computeIfAbsent(q.category(), ignored -> new int[3]);
                counts[0]++;
                totalQueries++;

                int rank = -1;
                for (int idx = 0; idx < candidates.size(); idx++) {
                    if (q.expectedEventId().equals(candidates.get(idx).eventId())) {
                        rank = idx + 1;
                        break;
                    }
                }
                if (rank == 1) {
                    counts[1]++;
                    totalR1++;
                }
                if (rank >= 1 && rank <= 5) {
                    counts[2]++;
                    totalR5++;
                }
                if (rank >= 1) {
                    double rr = 1.0 / rank;
                    mrrSumByCat.merge(q.category(), rr, Double::sum);
                    totalMrr += rr;
                }

                if ("CO_OCCUR_2HOP".equals(q.category())) {
                    hubCheckedQueries++;
                    boolean leakedHub = candidates.stream().anyMatch(c -> dataset.hubDistractorIds().contains(c.eventId()));
                    if (leakedHub) {
                        hubLeakQueries++;
                    }
                }
            }
        }

        List<CategoryMetrics> categoryMetrics = new ArrayList<>();
        for (Map.Entry<String, int[]> entry : hitsByCat.entrySet()) {
            String cat = entry.getKey();
            int[] c = entry.getValue();
            List<Double> lats = latByCat.getOrDefault(cat, List.of());
            double mrr = c[0] == 0 ? 0.0 : mrrSumByCat.getOrDefault(cat, 0.0) / c[0];
            categoryMetrics.add(new CategoryMetrics(
                    cat,
                    c[0],
                    c[0] == 0 ? 0.0 : (double) c[1] / c[0],
                    c[0] == 0 ? 0.0 : (double) c[2] / c[0],
                    mrr,
                    mean(lats),
                    percentile(lats, 0.50),
                    percentile(lats, 0.95),
                    percentile(lats, 0.99)
            ));
        }

        AssociativeMemoryStats stats = engine.stats();
        Runtime rt = Runtime.getRuntime();
        long usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);

        return new BenchmarkReport(
                backendName,
                dataset.events().size() + config.incrementalWrites(),
                stats.units(),
                stats.synapses(),
                stats.engrams(),
                usedHeapMb,
                bulkPersistMs,
                bulkIndexMs,
                bulkIndexEps,
                mean(incrementalLatenciesMs),
                percentile(incrementalLatenciesMs, 0.95),
                minorMs,
                minorReport.temporalSynapsesUpserted(),
                minorReport.correctionSynapsesUpserted(),
                majorMs,
                majorPruned,
                totalQueries == 0 ? 0.0 : (double) totalR1 / totalQueries,
                totalQueries == 0 ? 0.0 : (double) totalR5 / totalQueries,
                totalQueries == 0 ? 0.0 : totalMrr / totalQueries,
                percentile(allLatencies, 0.50),
                percentile(allLatencies, 0.95),
                percentile(allLatencies, 0.99),
                hubCheckedQueries == 0 ? 0.0 : (double) hubLeakQueries / hubCheckedQueries,
                isolationChecks == 0 ? 1.0 : (double) isolationPasses / isolationChecks,
                categoryMetrics
        );
    }

    private GeneratedDataset generateDataset(BenchmarkConfig config) {
        Random rng = new Random(config.seed());
        int chains = Math.max(2, config.chainsPerCategory());
        int goldenEventCount = chains * 10 + 10; // exact count of golden + hub distractor events
        int bgCount = Math.max(50, config.totalEvents() - goldenEventCount);

        List<MemoryEvent> events = new ArrayList<>(config.totalEvents() + 16);
        List<MemoryEventRelation> relations = new ArrayList<>(chains);
        List<GoldenQuery> queries = new ArrayList<>(chains * 5);
        Set<String> hubDistractorIds = new java.util.HashSet<>();

        Instant startTs = Instant.parse("2025-01-01T00:00:00Z");
        int seq = 0;

        // 1. Background open-domain corpus + deliberate high-frequency Hub terms (> 30% corpus ratio)
        int entityPool = Math.max(200, Math.min(4_000, config.totalEvents() / 12));
        int servicePool = Math.max(100, Math.min(2_000, config.totalEvents() / 25));
        int topicPool = Math.max(100, Math.min(2_500, config.totalEvents() / 20));
        String[] actions = {"扩容", "回滚", "压测", "巡检", "迁移", "限流", "复盘", "灰度发布", "缓存预热", "索引重建"};
        String[] themes = {"系统运维", "架构演进", "数据管道", "安全合规", "研发协作", "性能调优"};

        for (int i = 0; i < bgCount; i++) {
            Instant ts = startTs.plus(seq++, ChronoUnit.SECONDS);
            String person = "Eng" + rng.nextInt(entityPool);
            String service = "Svc" + rng.nextInt(servicePool);
            String topic = "bg-topic-" + rng.nextInt(topicPool);
            String action = actions[rng.nextInt(actions.length)];
            String theme = themes[rng.nextInt(themes.length)];
            boolean injectHub = (i % 3 == 0); // 33.3% corpus ratio -> guaranteed Hub (> 12%)
            String content = person + " 对 " + service + " 执行" + action
                    + (injectHub ? "，并在" + HUB_PHRASE_A + "与" + HUB_PHRASE_B + "中同步进展" : "，指标稳定");
            List<String> tags = injectHub ? List.of(HUB_PHRASE_A, HUB_PHRASE_B) : List.of("ops-" + (i % 80));
            events.add(new MemoryEvent(
                    "bg-" + i,
                    topic,
                    EventType.OBSERVATION,
                    service + "-" + action,
                    content,
                    tags,
                    List.of(person, service),
                    "工作",
                    theme,
                    service + action,
                    List.of(),
                    TemporalRange.point(ts, TemporalPrecision.EXACT, "bg", 0.85),
                    ts,
                    "benchmark-bg",
                    0.85,
                    false
            ));
        }

        // Plant hub-only distractor events (connected ONLY via HUB_PHRASE_A / HUB_PHRASE_B)
        for (int d = 0; d < 10; d++) {
            Instant ts = startTs.plus(seq++, ChronoUnit.SECONDS);
            String id = "hub-distractor-" + d;
            hubDistractorIds.add(id);
            events.add(new MemoryEvent(
                    id,
                    "hub-noise-" + d,
                    EventType.OBSERVATION,
                    "枢纽噪声-" + d,
                    HUB_PHRASE_A + " 和 " + HUB_PHRASE_B + " 讨论了无关噪声节点NoiseX" + d,
                    List.of(HUB_PHRASE_A, HUB_PHRASE_B),
                    List.of("NoiseX" + d),
                    "工作",
                    "例行同步",
                    "NoiseConcept" + d,
                    List.of(),
                    TemporalRange.point(ts, TemporalPrecision.EXACT, "hub", 0.85),
                    ts,
                    "benchmark-hub",
                    0.85,
                    false
            ));
        }

        // 2. Golden chains (placed at the latest timestamps so Minor Consolidation processes all of them!)
        Instant goldenStart = startTs.plus(bgCount + 100L, ChronoUnit.SECONDS);
        int gSeq = 0;

        for (int c = 0; c < chains; c++) {
            // (A) 2-hop CO_OCCUR chain (also deliberately tagged with Hub phrase on event A to verify Hub isolation!)
            String coA = "g-co-a-" + c;
            String coB = "g-co-b-" + c;
            Instant t1 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            Instant t2 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            events.add(new MemoryEvent(
                    coA,
                    "co-topic-a-" + c,
                    EventType.OBSERVATION,
                    "CO跳板A-" + c,
                    "AnchorCo" + c + " " + HUB_PHRASE_A + " BridgeCo" + c,
                    List.of(HUB_PHRASE_A),
                    List.of("AnchorCo" + c, "BridgeCo" + c),
                    "工作",
                    "CoThemeA" + c,
                    "CoBridge" + c,
                    List.of(),
                    TemporalRange.point(t1, TemporalPrecision.EXACT, "co", 0.95),
                    t1,
                    "benchmark-golden",
                    0.95,
                    false
            ));
            events.add(new MemoryEvent(
                    coB,
                    "co-topic-b-" + c,
                    EventType.OBSERVATION,
                    "CO目标B-" + c,
                    "BridgeCo" + c + " TargetCo" + c,
                    List.of("co-target-" + c),
                    List.of("BridgeCo" + c, "TargetCo" + c),
                    "工作",
                    "CoThemeB" + c,
                    "CoTarget" + c,
                    List.of(),
                    TemporalRange.point(t2, TemporalPrecision.EXACT, "co", 0.95),
                    t2,
                    "benchmark-golden",
                    0.95,
                    false
            ));
            queries.add(new GoldenQuery(
                    "CO_OCCUR_2HOP",
                    "AnchorCo" + c,
                    List.of(),
                    RecallMode.FAST,
                    Set.of(),
                    coB,
                    null
            ));

            // (B) 3-hop DEEP chain: AnchorDeep -> Mid1 -> Mid2 -> TargetDeep
            String dA = "g-deep-a-" + c;
            String dB = "g-deep-b-" + c;
            String dC = "g-deep-c-" + c;
            Instant td1 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            Instant td2 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            Instant td3 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            events.add(new MemoryEvent(
                    dA, "deep-a-" + c, EventType.OBSERVATION, "深跳A-" + c,
                    "AnchorDeep" + c + " -> Mid1Deep" + c,
                    List.of(), List.of("AnchorDeep" + c, "Mid1Deep" + c),
                    "工作", "DeepThemeA" + c, "DeepA" + c, List.of(),
                    TemporalRange.point(td1, TemporalPrecision.EXACT, "deep", 0.95), td1, "benchmark-golden", 0.95, false
            ));
            events.add(new MemoryEvent(
                    dB, "deep-b-" + c, EventType.OBSERVATION, "深跳B-" + c,
                    "Mid1Deep" + c + " -> Mid2Deep" + c,
                    List.of(), List.of("Mid1Deep" + c, "Mid2Deep" + c),
                    "工作", "DeepThemeB" + c, "DeepB" + c, List.of(),
                    TemporalRange.point(td2, TemporalPrecision.EXACT, "deep", 0.95), td2, "benchmark-golden", 0.95, false
            ));
            events.add(new MemoryEvent(
                    dC, "deep-c-" + c, EventType.OBSERVATION, "深跳C-" + c,
                    "Mid2Deep" + c + " -> TargetDeep" + c,
                    List.of(), List.of("Mid2Deep" + c, "TargetDeep" + c),
                    "工作", "DeepThemeC" + c, "DeepC" + c, List.of(),
                    TemporalRange.point(td3, TemporalPrecision.EXACT, "deep", 0.95), td3, "benchmark-golden", 0.95, false
            ));
            queries.add(new GoldenQuery(
                    "DEEP_3HOP",
                    "AnchorDeep" + c,
                    List.of(),
                    RecallMode.DEEP,
                    Set.of(),
                    dC,
                    null
            ));

            // (C) CORRECTION-only chain (disjoint topics & entities, linked solely by MemoryEventRelation.CORRECTS)
            String corrOld = "g-corr-old-" + c;
            String corrNew = "g-corr-new-" + c;
            Instant tc1 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            Instant tc2 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            events.add(new MemoryEvent(
                    corrOld, "corr-old-topic-" + c, EventType.OBSERVATION, "旧方案-" + c,
                    "AnchorCorr" + c + " OldSpec" + c,
                    List.of(), List.of("AnchorCorr" + c, "OldSpec" + c),
                    "工作", "CorrThemeOld" + c, "CorrOld" + c, List.of(),
                    TemporalRange.point(tc1, TemporalPrecision.EXACT, "corr", 0.95), tc1, "benchmark-golden", 0.95, false
            ));
            events.add(new MemoryEvent(
                    corrNew, "corr-new-topic-" + c, EventType.CORRECTION, "新纠偏-" + c,
                    "NewSpec" + c + " ResolvedVal" + c,
                    List.of("correction-" + c), List.of("NewSpec" + c, "ResolvedVal" + c),
                    "工作", "CorrThemeNew" + c, "CorrNew" + c, List.of(),
                    TemporalRange.point(tc2, TemporalPrecision.EXACT, "corr", 0.98), tc2, "benchmark-golden", 0.98, false
            ));
            relations.add(new MemoryEventRelation(
                    "rel-corr-" + c,
                    "corr-old-topic-" + c,
                    corrOld,
                    corrNew,
                    EventRelationType.CORRECTS,
                    0.98
            ));
            queries.add(new GoldenQuery(
                    "CORRECTION_ONLY",
                    "AnchorCorr" + c,
                    List.of(),
                    RecallMode.FAST,
                    Set.of(Synapse.RELATION_CORRECTION),
                    corrNew,
                    null
            ));
            queries.add(new GoldenQuery(
                    "CORRECTION_ISOLATION",
                    "AnchorCorr" + c,
                    List.of(),
                    RecallMode.FAST,
                    Set.of(Synapse.RELATION_CO_OCCUR),
                    corrOld,
                    corrNew
            ));

            // (D) Multi-entity joint seeding chain (left distractor + right distractor + joint target)
            String mLeft = "g-multi-l-" + c;
            String mRight = "g-multi-r-" + c;
            String mJoint = "g-multi-j-" + c;
            Instant tm1 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            Instant tm2 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            Instant tm3 = goldenStart.plus(gSeq++, ChronoUnit.SECONDS);
            events.add(new MemoryEvent(
                    mLeft, "multi-l-" + c, EventType.OBSERVATION, "单实体左-" + c,
                    "JointLeft" + c + " LeftOnly" + c,
                    List.of(), List.of("JointLeft" + c, "LeftOnly" + c),
                    "工作", "MultiThemeL" + c, "MultiL" + c, List.of(),
                    TemporalRange.point(tm1, TemporalPrecision.EXACT, "multi", 0.92), tm1, "benchmark-golden", 0.92, false
            ));
            events.add(new MemoryEvent(
                    mRight, "multi-r-" + c, EventType.OBSERVATION, "单实体右-" + c,
                    "JointRight" + c + " RightOnly" + c,
                    List.of(), List.of("JointRight" + c, "RightOnly" + c),
                    "工作", "MultiThemeR" + c, "MultiR" + c, List.of(),
                    TemporalRange.point(tm2, TemporalPrecision.EXACT, "multi", 0.92), tm2, "benchmark-golden", 0.92, false
            ));
            events.add(new MemoryEvent(
                    mJoint, "multi-j-" + c, EventType.CONFIRMATION, "双实体交汇-" + c,
                    "JointLeft" + c + " JointRight" + c + " JointTarget" + c,
                    List.of("joint-" + c), List.of("JointLeft" + c, "JointRight" + c, "JointTarget" + c),
                    "工作", "MultiThemeJ" + c, "MultiJ" + c, List.of(),
                    TemporalRange.point(tm3, TemporalPrecision.EXACT, "multi", 0.96), tm3, "benchmark-golden", 0.96, false
            ));
            queries.add(new GoldenQuery(
                    "MULTI_ENTITY",
                    "",
                    List.of("JointLeft" + c, "JointRight" + c),
                    RecallMode.FAST,
                    Set.of(),
                    mJoint,
                    null
            ));
        }

        Instant baselineWatermark = goldenStart.minus(1L, ChronoUnit.SECONDS);
        return new GeneratedDataset(events, relations, queries, hubDistractorIds, baselineWatermark);
    }

    private static double mean(List<Double> values) {
        if (values == null || values.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        for (double v : values) {
            sum += v;
        }
        return sum / values.size();
    }

    private static double percentile(List<Double> values, double p) {
        if (values == null || values.isEmpty()) {
            return 0.0;
        }
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        idx = Math.max(0, Math.min(sorted.size() - 1, idx));
        return sorted.get(idx);
    }
}
