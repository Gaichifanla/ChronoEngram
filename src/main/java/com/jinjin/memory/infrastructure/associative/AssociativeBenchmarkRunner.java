package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.CompactionState;
import com.jinjin.memory.domain.ConsolidationReport;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine.AssociativeCandidate;
import com.jinjin.memory.infrastructure.associative.RichYearCorpusGenerator.GoldenBundle;
import com.jinjin.memory.infrastructure.associative.RichYearCorpusGenerator.GoldenQuery;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresAssociativeBulkLoader;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresAssociativeBulkLoader.BulkLoadResult;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresConfig;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reproducible large-scale 1-year rich-content benchmark runner for the sparse associative memory engine.
 * Supports:
 * 1) End-to-end JSONL / general repository benchmarks on rich 1-year multi-domain narratives.
 * 2) Constant-memory 10M+ event PostgreSQL 16 streaming COPY ingestion + recursive CTE recall benchmarks.
 * 3) Constant-memory 10M+ event streaming generation + SparseUnitEncoder throughput & Zipfian distribution stress tests.
 */
public class AssociativeBenchmarkRunner {

    public record BenchmarkConfig(
            long totalEvents,
            int chainsPerCategory,
            int incrementalWrites,
            int queryRepeats,
            boolean runMajorCompaction,
            int batchSize,
            long seed
    ) {
        public BenchmarkConfig(
                int totalEvents,
                int chainsPerCategory,
                int incrementalWrites,
                int queryRepeats,
                boolean runMajorCompaction,
                long seed
        ) {
            this(totalEvents, chainsPerCategory, incrementalWrites, queryRepeats, runMajorCompaction, 50_000, seed);
        }

        public static BenchmarkConfig defaultScale(long totalEvents) {
            int chains = (int) Math.max(5L, Math.min(20L, totalEvents / 250L));
            int inc = (int) Math.max(20L, Math.min(200L, totalEvents / 50L));
            int repeats = totalEvents >= 50_000L ? 3 : 4;
            return new BenchmarkConfig(totalEvents, chains, inc, repeats, true, 50_000, 20261231L);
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
            long totalEvents,
            String timeSpanDescription,
            double avgContentChars,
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
            sb.append("=== ChronoEngram 1-Year Rich Sparse Associative Benchmark (").append(backendName).append(") ===\n");
            sb.append(String.format(Locale.ROOT,
                    "Scale: %,d events (%s, avg %.0f chars/event) | Units: %,d | Synapses: %,d | Engrams: %,d | Heap: %d MB%n",
                    totalEvents, timeSpanDescription, avgContentChars, unitCount, synapseCount, engramCount, usedHeapMb));
            sb.append(String.format(Locale.ROOT,
                    "Write & Index: persist/COPY=%,d ms | index/finalize=%,d ms (%,.0f events/s) | live learn() avg=%.2f ms, P95=%.2f ms%n",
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
                    "%-20s %6s %8s %8s %7s %8s %8s %8s%n",
                    "Category", "Queries", "R@1", "R@5", "MRR", "P50(ms)", "P95(ms)", "P99(ms)"));
            for (CategoryMetrics m : categories) {
                sb.append(String.format(Locale.ROOT,
                        "%-20s %6d %7.1f%% %7.1f%% %7.3f %8.2f %8.2f %8.2f%n",
                        m.category(), m.queryCount(),
                        m.recallAt1() * 100.0, m.recallAt5() * 100.0, m.mrr(),
                        m.p50Ms(), m.p95Ms(), m.p99Ms()));
            }
            return sb.toString();
        }
    }

    public record StreamingStressReport(
            long totalEvents,
            String timeSpanDescription,
            double avgContentChars,
            long distinctUnits,
            long totalPostings,
            double avgUnitsPerEvent,
            int detectedHubs,
            List<String> topHotTerms,
            long elapsedMs,
            double throughputEps,
            long peakUsedHeapMb
    ) {
        public String formatMarkdown() {
            return String.format(Locale.ROOT,
                    "=== ChronoEngram 10M-Scale Streaming Rich Corpus & Encoder Stress Test ===%n"
                            + "Scale: %,d events (%s, avg %.1f chars/event)%n"
                            + "Sparse Encoding: %,d distinct units | %,d total postings (avg %.2f units/event)%n"
                            + "Throughput: %,d ms total (%,.0f events/s) | Peak Heap: %d MB (constant O(1) streaming)%n"
                            + "Hub Detection (>12%% corpus ratio): %d super-Hubs automatically isolated%n"
                            + "Top Zipfian Hot/Hub Terms: %s%n",
                    totalEvents, timeSpanDescription, avgContentChars,
                    distinctUnits, totalPostings, avgUnitsPerEvent,
                    elapsedMs, throughputEps, peakUsedHeapMb,
                    detectedHubs, String.join(", ", topHotTerms));
        }
    }

    /**
     * End-to-end 1-year rich-content benchmark for JSONL or standard repositories (recommended up to ~100K events).
     */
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
                Math.max(500, config.chainsPerCategory() * 16)
        );

        int bgCount = (int) Math.max(50L, Math.min(Integer.MAX_VALUE, config.totalEvents() - (config.chainsPerCategory() * 12L + 12L)));
        List<MemoryEvent> allEvents = new ArrayList<>(bgCount + config.chainsPerCategory() * 14 + 32);
        AtomicLong totalChars = new AtomicLong();
        RichYearCorpusGenerator.streamBackgroundYearEvents(bgCount, config.batchSize(), config.seed(), batch -> {
            for (MemoryEvent e : batch) {
                totalChars.addAndGet(e.content().length());
            }
            allEvents.addAll(batch);
        });

        Instant baselineWatermark = RichYearCorpusGenerator.YEAR_END.plusSeconds(600);
        GoldenBundle golden = RichYearCorpusGenerator.buildCrossYearGoldenBundle(config.chainsPerCategory(), baselineWatermark);
        for (MemoryEvent e : golden.events()) {
            totalChars.addAndGet(e.content().length());
        }
        allEvents.addAll(golden.events());

        long tPersistStart = System.nanoTime();
        memoryRepository.appendAll(allEvents);
        if (!golden.relations().isEmpty()) {
            timelineRepository.replaceAll(golden.relations());
        }
        long bulkPersistMs = (System.nanoTime() - tPersistStart) / 1_000_000L;

        long tRebuildStart = System.nanoTime();
        engine.rebuild(allEvents, null);
        long bulkIndexMs = Math.max(1L, (System.nanoTime() - tRebuildStart) / 1_000_000L);
        double bulkIndexEps = allEvents.size() * 1000.0 / bulkIndexMs;

        // Place compaction watermark right before golden chains so Minor Consolidation weaves all golden TEMPORAL & CORRECTION edges
        associativeRepository.saveCompactionState(new CompactionState(
                golden.baselineWatermark(),
                Instant.now(),
                null,
                0L
        ));

        List<Double> incrementalLatenciesMs = measureIncrementalWrites(
                memoryRepository, engine, config.incrementalWrites(), baselineWatermark.plusSeconds(10_000)
        );

        long tMinorStart = System.nanoTime();
        ConsolidationReport minorReport = consolidator.consolidateMinor();
        long minorMs = (System.nanoTime() - tMinorStart) / 1_000_000L;

        long majorMs = 0L;
        int majorPruned = 0;
        if (config.runMajorCompaction()) {
            long tMajorStart = System.nanoTime();
            ConsolidationReport majorReport = consolidator.consolidateMajor();
            majorMs = (System.nanoTime() - tMajorStart) / 1_000_000L;
            majorPruned = majorReport.prunedSynapses();
        }

        double avgChars = allEvents.isEmpty() ? 0.0 : (double) totalChars.get() / allEvents.size();
        return evaluateQueriesAndBuildReport(
                backendName,
                allEvents.size() + config.incrementalWrites(),
                "2025-01-01 .. 2025-12-31 (365d)",
                avgChars,
                engine,
                golden,
                config.queryRepeats(),
                bulkPersistMs,
                bulkIndexMs,
                bulkIndexEps,
                incrementalLatenciesMs,
                minorMs,
                minorReport,
                majorMs,
                majorPruned
        );
    }

    /**
     * Constant-memory 10M+ event PostgreSQL 16 benchmark using native COPY FROM STDIN,
     * zero-heap in-database Major Compaction, and single-round-trip WITH RECURSIVE CTE recall.
     */
    public BenchmarkReport runPostgresStreaming(
            String backendName,
            DataSource dataSource,
            PostgresConfig pgConfig,
            MemoryRepository memoryRepository,
            MemoryTimelineRepository timelineRepository,
            AssociativeMemoryRepository associativeRepository,
            BenchmarkConfig config
    ) throws IOException {
        return runPostgresStreaming(
                backendName, dataSource, pgConfig, memoryRepository, timelineRepository, associativeRepository, config, false
        );
    }

    public BenchmarkReport runPostgresStreaming(
            String backendName,
            DataSource dataSource,
            PostgresConfig pgConfig,
            MemoryRepository memoryRepository,
            MemoryTimelineRepository timelineRepository,
            AssociativeMemoryRepository associativeRepository,
            BenchmarkConfig config,
            boolean printExplainPlan
    ) throws IOException {
        SparseUnitEncoder encoder = new SparseUnitEncoder();
        AssociativeMemoryEngine engine = new AssociativeMemoryEngine(associativeRepository, encoder);
        AssociativeConsolidator consolidator = new AssociativeConsolidator(
                pgConfig.namespace(),
                memoryRepository,
                timelineRepository,
                associativeRepository,
                engine,
                Math.max(500, config.chainsPerCategory() * 16)
        );

        long goldenSize = config.chainsPerCategory() * 12L + 12L;
        long bgCount = Math.max(50L, config.totalEvents() - goldenSize);

        PostgresAssociativeBulkLoader bulkLoader = new PostgresAssociativeBulkLoader(dataSource, pgConfig, encoder);
        AtomicLong totalChars = new AtomicLong();
        AtomicLong progressCount = new AtomicLong();
        long tStreamStart = System.nanoTime();

        RichYearCorpusGenerator.streamBackgroundYearEvents(bgCount, config.batchSize(), config.seed(), batch -> {
            try {
                for (MemoryEvent e : batch) {
                    totalChars.addAndGet(e.content().length());
                }
                bulkLoader.ingestBatch(batch);
                long done = progressCount.addAndGet(batch.size());
                if (done % 500_000L == 0 || done == bgCount) {
                    long sec = Math.max(1L, (System.nanoTime() - tStreamStart) / 1_000_000_000L);
                    System.out.printf(Locale.ROOT,
                            "[PG-COPY] Loaded %,d / %,d events (%,d events/s)...%n",
                            done, bgCount, done / sec);
                }
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });

        BulkLoadResult loadResult = bulkLoader.finishAndAnalyze();
        long totalLoadMs = Math.max(1L, loadResult.copyElapsedMs() + loadResult.finalizeElapsedMs());
        double bulkEps = loadResult.eventsLoaded() * 1000.0 / totalLoadMs;

        // Establish watermark right after bulk background load, then ingest cross-year golden chains via live learn()
        Instant baselineWatermark = RichYearCorpusGenerator.YEAR_END.plusSeconds(600);
        associativeRepository.saveCompactionState(new CompactionState(
                baselineWatermark,
                Instant.now(),
                null,
                0L
        ));

        GoldenBundle golden = RichYearCorpusGenerator.buildCrossYearGoldenBundle(config.chainsPerCategory(), baselineWatermark);
        memoryRepository.appendAll(golden.events());
        for (MemoryEvent e : golden.events()) {
            totalChars.addAndGet(e.content().length());
            engine.learn(e);
        }
        if (!golden.relations().isEmpty()) {
            timelineRepository.replaceAll(golden.relations());
        }

        // Measure live O(1) incremental writes on top of the 10M-row PostgreSQL database
        List<Double> incrementalLatenciesMs = measureIncrementalWrites(
                memoryRepository, engine, config.incrementalWrites(), baselineWatermark.plusSeconds(10_000)
        );

        long tMinorStart = System.nanoTime();
        ConsolidationReport minorReport = consolidator.consolidateMinor();
        long minorMs = (System.nanoTime() - tMinorStart) / 1_000_000L;

        long majorMs = 0L;
        int majorPruned = 0;
        if (config.runMajorCompaction()) {
            long tMajorStart = System.nanoTime();
            ConsolidationReport majorReport = consolidator.consolidateMajorInPlace();
            majorMs = (System.nanoTime() - tMajorStart) / 1_000_000L;
            majorPruned = majorReport.prunedSynapses();
        }

        long totalCount = loadResult.eventsLoaded() + golden.events().size() + config.incrementalWrites();
        double avgChars = (loadResult.eventsLoaded() + golden.events().size()) == 0
                ? 0.0
                : (double) totalChars.get() / (loadResult.eventsLoaded() + golden.events().size());

        BenchmarkReport report = evaluateQueriesAndBuildReport(
                backendName,
                totalCount,
                "2025-01-01 .. 2025-12-31 (365d)",
                avgChars,
                engine,
                golden,
                config.queryRepeats(),
                loadResult.copyElapsedMs(),
                loadResult.finalizeElapsedMs(),
                bulkEps,
                incrementalLatenciesMs,
                minorMs,
                minorReport,
                majorMs,
                majorPruned
        );

        if (printExplainPlan
                && associativeRepository instanceof PostgresAssociativeMemoryRepository pgRepo
                && !golden.queries().isEmpty()) {
            GoldenQuery sample = golden.queries().getFirst();
            AssociativeMemoryEngine.ResolvedSeeds seeds = engine.resolveSeeds(sample.query(), sample.explicitEntities());
            List<String> plan = pgRepo.explainRecursiveSpread(
                    sample.mode().toSpreadQuery(seeds.activations(), seeds.totalDocs(), sample.relationKinds(), 16)
            );
            System.out.println("\n=== PostgreSQL 16 EXPLAIN (ANALYZE, BUFFERS) [Sample: " + sample.category() + "] ===");
            plan.forEach(System.out::println);
        }

        engine.flushPendingTouches();
        return report;
    }

    /**
     * Constant-memory 10M-scale streaming corpus + SparseUnitEncoder stress test (runs anywhere without a PG server).
     * Verifies O(1) streaming memory, 365-day rich-content encoding throughput, Zipfian vocabulary & Hub isolation.
     */
    public StreamingStressReport runStreamingEncoderStress(long totalEvents, int batchSize, long seed) {
        SparseUnitEncoder encoder = new SparseUnitEncoder();
        Map<String, long[]> docFreqByNorm = new HashMap<>(262_144);
        Map<String, String> labelByNorm = new HashMap<>(262_144);
        AtomicLong totalChars = new AtomicLong();
        AtomicLong totalPostings = new AtomicLong();
        AtomicLong peakHeapMb = new AtomicLong();
        AtomicLong processed = new AtomicLong();

        long t0 = System.nanoTime();
        RichYearCorpusGenerator.streamBackgroundYearEvents(totalEvents, batchSize, seed, batch -> {
            List<List<EncodedUnit>> batchEncoded = batch.parallelStream()
                    .map(encoder::encodeRecord)
                    .toList();
            for (int i = 0; i < batch.size(); i++) {
                totalChars.addAndGet(batch.get(i).content().length());
                List<EncodedUnit> encoded = batchEncoded.get(i);
                totalPostings.addAndGet(encoded.size());
                for (EncodedUnit u : encoded) {
                    String norm = TextNormalizer.normalize(u.label());
                    long[] box = docFreqByNorm.get(norm);
                    if (box == null) {
                        docFreqByNorm.put(norm, new long[]{1L, u.type() == MemoryUnitType.SCHEMA ? 1L : 0L});
                        labelByNorm.put(norm, u.label());
                    } else {
                        box[0]++;
                    }
                }
            }
            long done = processed.addAndGet(batch.size());
            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
            peakHeapMb.accumulateAndGet(usedMb, Math::max);
            if (done % 2_000_000L == 0 || done == totalEvents) {
                long sec = Math.max(1L, (System.nanoTime() - t0) / 1_000_000_000L);
                System.out.printf(Locale.ROOT,
                        "[STREAM-10M] Encoded %,d / %,d events (%,d events/s | units=%,d | heap=%d MB)%n",
                        done, totalEvents, done / sec, docFreqByNorm.size(), usedMb);
            }
        });
        long elapsedMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        Runtime rt = Runtime.getRuntime();
        peakHeapMb.accumulateAndGet((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L), Math::max);

        int hubCount = 0;
        for (long[] box : docFreqByNorm.values()) {
            MemoryUnitType unitType = box[1] == 1L ? MemoryUnitType.SCHEMA : MemoryUnitType.ENTITY;
            if (AssociativeScoring.isHub(unitType, box[0], totalEvents)) {
                hubCount++;
            }
        }
        List<String> topHot = docFreqByNorm.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, long[]> e) -> e.getValue()[0]).reversed())
                .limit(10)
                .map(e -> String.format(Locale.ROOT, "%s(%.1f%%)",
                        labelByNorm.getOrDefault(e.getKey(), e.getKey()),
                        100.0 * e.getValue()[0] / Math.max(1L, totalEvents)))
                .toList();

        return new StreamingStressReport(
                totalEvents,
                "2025-01-01 .. 2025-12-31 (365d)",
                (double) totalChars.get() / Math.max(1L, totalEvents),
                docFreqByNorm.size(),
                totalPostings.get(),
                (double) totalPostings.get() / Math.max(1L, totalEvents),
                hubCount,
                topHot,
                elapsedMs,
                totalEvents * 1000.0 / elapsedMs,
                peakHeapMb.get()
        );
    }

    private List<Double> measureIncrementalWrites(
            MemoryRepository memoryRepository,
            AssociativeMemoryEngine engine,
            int incrementalWrites,
            Instant startTs
    ) throws IOException {
        List<Double> latencies = new ArrayList<>(incrementalWrites);
        for (int i = 0; i < incrementalWrites; i++) {
            Instant ts = startTs.plus(i + 1L, ChronoUnit.SECONDS);
            MemoryEvent incEvent = new MemoryEvent(
                    "yr-inc-" + i,
                    "yr-inc-topic-" + (i % 40),
                    EventType.ACTION,
                    "实时增量运维记录-" + i,
                    "2026年Q1增量观测：工程师 LiveOwner" + i + " 针对核心组件「LiveModule" + (i % 60)
                            + "」完成压测基线校验，峰值 QPS 18400 下 P99 保持在 42ms，并同步归档连接池与重试参数。",
                    List.of("live-inc", "baseline"),
                    List.of("LiveOwner" + i, "LiveModule" + (i % 60)),
                    "工程",
                    "实时观测",
                    "LiveConcept" + (i % 60),
                    List.of(),
                    TemporalRange.point(ts, TemporalPrecision.EXACT, "2026-01", 0.95),
                    ts,
                    "benchmark-live",
                    0.95,
                    false
            );
            memoryRepository.append(incEvent);
            long t0 = System.nanoTime();
            engine.learn(incEvent);
            latencies.add((System.nanoTime() - t0) / 1_000_000.0);
        }
        return latencies;
    }

    private BenchmarkReport evaluateQueriesAndBuildReport(
            String backendName,
            long totalEvents,
            String timeSpanDescription,
            double avgContentChars,
            AssociativeMemoryEngine engine,
            GoldenBundle golden,
            int queryRepeats,
            long bulkPersistMs,
            long bulkIndexMs,
            double bulkIndexEps,
            List<Double> incrementalLatenciesMs,
            long minorMs,
            ConsolidationReport minorReport,
            long majorMs,
            int majorPruned
    ) throws IOException {
        // Warm up JVM & DB planner/buffer pool
        for (int w = 0; w < Math.min(12, golden.queries().size()); w++) {
            GoldenQuery q = golden.queries().get(w);
            engine.recallCandidates(q.query(), q.explicitEntities(), 8, q.mode(), q.relationKinds());
        }

        Map<String, List<Double>> latByCat = new LinkedHashMap<>();
        Map<String, int[]> hitsByCat = new LinkedHashMap<>();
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

        for (int rep = 0; rep < Math.max(1, queryRepeats); rep++) {
            for (GoldenQuery q : golden.queries()) {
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

                if ("CROSS_YEAR_2HOP".equals(q.category())) {
                    hubCheckedQueries++;
                    boolean leakedHub = candidates.stream().anyMatch(c -> golden.hubDistractorIds().contains(c.eventId()));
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
                totalEvents,
                timeSpanDescription,
                avgContentChars,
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
