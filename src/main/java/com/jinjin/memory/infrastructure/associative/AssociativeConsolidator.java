package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.CompactionState;
import com.jinjin.memory.domain.ConsolidationReport;
import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository.EngramPosting;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * LSM-tree style background associative consolidation / compaction engine.
 *
 * Foreground writes remain pure O(1) incremental appends; this consolidator runs asynchronously
 * in two modes:
 * - Minor Consolidation (incremental watermark): backfills missing postings and weaves cross-event
 *   TEMPORAL (same-topic sequential) and CORRECTION (old -> revised) synapses.
 * - Major Consolidation (full compaction): globally recalibrates directed PMI/IDF weights,
 *   strips synapses on newly-grown Hub units (preserving lossless postings), caps per-unit fan-out,
 *   removes orphan postings for deleted events, and compacts storage logs / degree stats.
 */
public class AssociativeConsolidator {
    public static final int DEFAULT_MINOR_BATCH_LIMIT = 500;
    public static final int MAX_BRIDGE_UNITS_PER_EVENT = 6;
    public static final int MAX_OUTGOING_PER_UNIT = 64;
    public static final double MIN_PRUNE_WEIGHT = 0.025;

    private static final double TEMPORAL_FORWARD_BOOST = 0.90;
    private static final double TEMPORAL_BACKWARD_BOOST = 0.65;
    private static final double CORRECTION_FORWARD_BOOST = 1.25;
    private static final double CORRECTION_BACKWARD_BOOST = 0.60;

    private final String namespace;
    private final MemoryRepository memoryRepository;
    private final MemoryTimelineRepository timelineRepository;
    private final AssociativeMemoryRepository associativeRepository;
    private final AssociativeMemoryEngine associativeEngine;
    private final int minorBatchLimit;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public AssociativeConsolidator(
            String namespace,
            MemoryRepository memoryRepository,
            MemoryTimelineRepository timelineRepository,
            AssociativeMemoryRepository associativeRepository,
            AssociativeMemoryEngine associativeEngine
    ) {
        this(namespace, memoryRepository, timelineRepository, associativeRepository, associativeEngine, DEFAULT_MINOR_BATCH_LIMIT);
    }

    public AssociativeConsolidator(
            String namespace,
            MemoryRepository memoryRepository,
            MemoryTimelineRepository timelineRepository,
            AssociativeMemoryRepository associativeRepository,
            AssociativeMemoryEngine associativeEngine,
            int minorBatchLimit
    ) {
        this.namespace = (namespace == null || namespace.isBlank()) ? "default" : namespace;
        this.memoryRepository = memoryRepository;
        this.timelineRepository = timelineRepository;
        this.associativeRepository = associativeRepository;
        this.associativeEngine = associativeEngine;
        this.minorBatchLimit = Math.max(10, minorBatchLimit);
    }

    public ConsolidationReport consolidateMinor() throws IOException {
        return consolidate(false);
    }

    public ConsolidationReport consolidateMajor() throws IOException {
        return consolidate(true);
    }

    /**
     * Zero-full-event-load Major maintenance pass for 10M+ scale databases (after Minor watermark weaving):
     * cleans orphan postings, runs in-database global weight recalibration, prunes Hub/weak/excess-fan-out synapses,
     * and compacts storage degree & engram counters without loading millions of MemoryEvents into JVM heap.
     */
    public ConsolidationReport consolidateMajorInPlace() throws IOException {
        if (!running.compareAndSet(false, true)) {
            CompactionState current = associativeRepository.loadCompactionState();
            return new ConsolidationReport(
                    namespace, true, 0, 0, 0, 0, 0, 0, 0, false,
                    current.lastProcessedLearnedAt(), 0L
            );
        }
        long startedNs = System.nanoTime();
        try {
            Instant now = Instant.now();
            CompactionState previousState = associativeRepository.loadCompactionState();
            int orphanPostingsRemoved = associativeRepository.pruneDeletedEventPostings(Set.of());
            long globalDocs = Math.max(1L, associativeRepository.countEngrams());

            Set<String> hubUnitIds = associativeRepository.loadAllUnits().stream()
                    .filter(u -> AssociativeMemoryEngine.isHub(u, globalDocs))
                    .map(MemoryUnit::id)
                    .collect(Collectors.toSet());

            int recalibratedSynapses = associativeRepository
                    .recalibrateWeightsInPlace(globalDocs, hubUnitIds, MIN_PRUNE_WEIGHT)
                    .orElse(0);
            int prunedSynapses = associativeRepository.pruneHubAndWeakSynapses(
                    hubUnitIds, MIN_PRUNE_WEIGHT, MAX_OUTGOING_PER_UNIT
            );
            boolean storageCompacted = associativeRepository.compactStorage();

            CompactionState nextState = new CompactionState(
                    previousState.lastProcessedLearnedAt(),
                    now,
                    now,
                    previousState.runsCount() + 1
            );
            associativeRepository.saveCompactionState(nextState);

            long elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L;
            return new ConsolidationReport(
                    namespace, true, 0, 0, 0, 0,
                    recalibratedSynapses, prunedSynapses, orphanPostingsRemoved,
                    storageCompacted, previousState.lastProcessedLearnedAt(), elapsedMs
            );
        } finally {
            running.set(false);
        }
    }

    public ConsolidationReport consolidate(boolean major) throws IOException {
        if (!running.compareAndSet(false, true)) {
            CompactionState current = associativeRepository.loadCompactionState();
            return new ConsolidationReport(
                    namespace, major, 0, 0, 0, 0, 0, 0, 0, false,
                    current.lastProcessedLearnedAt(), 0L
            );
        }
        long startedNs = System.nanoTime();
        try {
            Instant now = Instant.now();
            CompactionState previousState = associativeRepository.loadCompactionState();

            // 1. Select batch: watermark incremental for Minor, full active corpus for Major
            List<MemoryEvent> batch;
            if (major) {
                batch = memoryRepository.load().stream()
                        .filter(e -> !e.deleted())
                        .sorted(Comparator.comparing(MemoryEvent::learnedAt))
                        .toList();
            } else {
                batch = memoryRepository.findLearnedAfter(previousState.lastProcessedLearnedAt(), minorBatchLimit);
                if (batch.isEmpty()) {
                    long elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L;
                    return new ConsolidationReport(
                            namespace, false, 0, 0, 0, 0, 0, 0, 0, false,
                            previousState.lastProcessedLearnedAt(), elapsedMs
                    );
                }
            }

            Set<String> batchIds = batch.stream().map(MemoryEvent::id).collect(Collectors.toCollection(LinkedHashSet::new));

            // 2. Backfill postings for any event missing associative index entries
            Map<String, List<EngramPosting>> postingsByEvent = new LinkedHashMap<>(
                    associativeRepository.findPostingsByEventIds(batchIds)
            );
            int backfilled = 0;
            List<String> backfilledIds = new ArrayList<>();
            for (MemoryEvent event : batch) {
                if (!postingsByEvent.containsKey(event.id())) {
                    associativeEngine.learn(event);
                    backfilled++;
                    backfilledIds.add(event.id());
                }
            }
            if (!backfilledIds.isEmpty()) {
                postingsByEvent.putAll(associativeRepository.findPostingsByEventIds(backfilledIds));
            }

            long totalDocs = Math.max(1L, associativeRepository.countEngrams());

            // 3. Gather topic timelines & cognitive relations touched by this batch
            Set<String> touchedTopics = batch.stream()
                    .map(MemoryEvent::topicKey)
                    .filter(t -> t != null && !t.isBlank())
                    .collect(Collectors.toCollection(LinkedHashSet::new));

            List<MemoryEvent> topicEvents = major
                    ? batch
                    : memoryRepository.findByTopicKeys(touchedTopics);

            List<MemoryEventRelation> relevantRelations = timelineRepository.loadRelations().stream()
                    .filter(rel -> rel.type() == EventRelationType.CORRECTS
                            || rel.type() == EventRelationType.UPDATES
                            || rel.type() == EventRelationType.CONFIRMS)
                    .filter(rel -> major || batchIds.contains(rel.fromEventId()) || batchIds.contains(rel.toEventId()))
                    .toList();

            // Load postings for any neighbor events not already fetched
            Set<String> extraEventIds = new LinkedHashSet<>();
            for (MemoryEvent e : topicEvents) {
                if (!postingsByEvent.containsKey(e.id())) {
                    extraEventIds.add(e.id());
                }
            }
            for (MemoryEventRelation rel : relevantRelations) {
                if (!postingsByEvent.containsKey(rel.fromEventId())) {
                    extraEventIds.add(rel.fromEventId());
                }
                if (!postingsByEvent.containsKey(rel.toEventId())) {
                    extraEventIds.add(rel.toEventId());
                }
            }
            if (!extraEventIds.isEmpty()) {
                postingsByEvent.putAll(associativeRepository.findPostingsByEventIds(extraEventIds));
            }

            // Load unit metadata to filter hubs and compute accurate directed weights
            Map<String, MemoryUnit> unitsById = new HashMap<>();
            if (major) {
                for (MemoryUnit u : associativeRepository.loadAllUnits()) {
                    unitsById.put(u.id(), u);
                }
            } else {
                Set<String> neededUnitIds = new LinkedHashSet<>();
                for (List<EngramPosting> list : postingsByEvent.values()) {
                    for (EngramPosting p : list) {
                        neededUnitIds.add(p.unitId());
                    }
                }
                unitsById.putAll(associativeRepository.findUnitsByIds(neededUnitIds));
            }

            // 4. Weave cross-event TEMPORAL synapses along sequential same-topic events
            Map<String, Long> temporalEdgeCounts = new LinkedHashMap<>();
            Map<String, Double> temporalBoostByEdge = new HashMap<>();
            Map<String, List<MemoryEvent>> byTopic = topicEvents.stream()
                    .filter(e -> !e.deleted() && e.topicKey() != null && !e.topicKey().isBlank())
                    .collect(Collectors.groupingBy(MemoryEvent::topicKey, LinkedHashMap::new, Collectors.toList()));

            for (List<MemoryEvent> timeline : byTopic.values()) {
                timeline.sort(Comparator.comparing((MemoryEvent e) -> e.occurredTime().start())
                        .thenComparing(MemoryEvent::learnedAt));
                for (int i = 1; i < timeline.size(); i++) {
                    MemoryEvent prev = timeline.get(i - 1);
                    MemoryEvent curr = timeline.get(i);
                    if (!major && !batchIds.contains(prev.id()) && !batchIds.contains(curr.id())) {
                        continue;
                    }
                    List<String> prevUnits = topNonHubUnits(postingsByEvent.get(prev.id()), unitsById, totalDocs);
                    List<String> currUnits = topNonHubUnits(postingsByEvent.get(curr.id()), unitsById, totalDocs);
                    accumulateBridges(prevUnits, currUnits, TEMPORAL_FORWARD_BOOST, TEMPORAL_BACKWARD_BOOST,
                            temporalEdgeCounts, temporalBoostByEdge);
                }
            }

            List<Synapse> temporalSynapses = buildWovenSynapses(
                    temporalEdgeCounts, temporalBoostByEdge, Synapse.RELATION_TEMPORAL, unitsById, totalDocs, now
            );

            // 5. Weave cross-event CORRECTION synapses (old observation -> revised correction/update)
            Map<String, Long> correctionEdgeCounts = new LinkedHashMap<>();
            Map<String, Double> correctionBoostByEdge = new HashMap<>();
            for (MemoryEventRelation rel : relevantRelations) {
                List<String> oldUnits = topNonHubUnits(postingsByEvent.get(rel.fromEventId()), unitsById, totalDocs);
                List<String> newUnits = topNonHubUnits(postingsByEvent.get(rel.toEventId()), unitsById, totalDocs);
                accumulateBridges(oldUnits, newUnits, CORRECTION_FORWARD_BOOST, CORRECTION_BACKWARD_BOOST,
                        correctionEdgeCounts, correctionBoostByEdge);
            }

            List<Synapse> correctionSynapses = buildWovenSynapses(
                    correctionEdgeCounts, correctionBoostByEdge, Synapse.RELATION_CORRECTION, unitsById, totalDocs, now
            );

            List<Synapse> wovenAll = new ArrayList<>(temporalSynapses.size() + correctionSynapses.size());
            wovenAll.addAll(temporalSynapses);
            wovenAll.addAll(correctionSynapses);
            if (!wovenAll.isEmpty()) {
                associativeRepository.upsertIncremental(List.of(), wovenAll, List.of());
            }

            // 6. Major Compaction: orphan cleanup + global weight recalibration + hub stripping + storage compaction
            int orphanPostingsRemoved = 0;
            int recalibratedSynapses = 0;
            int prunedSynapses = 0;
            boolean storageCompacted = false;

            if (major) {
                Set<String> activeIds = batch.stream().map(MemoryEvent::id).collect(Collectors.toSet());
                orphanPostingsRemoved = associativeRepository.pruneDeletedEventPostings(activeIds);

                // Refresh totalDocs after orphan cleanup
                long globalDocs = Math.max(1L, associativeRepository.countEngrams());
                Set<String> hubUnitIds = unitsById.values().stream()
                        .filter(u -> AssociativeMemoryEngine.isHub(u, globalDocs))
                        .map(MemoryUnit::id)
                        .collect(Collectors.toSet());

                // Globally recalibrate weights: prefer zero-heap SQL set-based update on PostgreSQL
                java.util.Optional<Integer> inPlaceUpdated = associativeRepository.recalibrateWeightsInPlace(
                        globalDocs, hubUnitIds, MIN_PRUNE_WEIGHT
                );
                if (inPlaceUpdated.isPresent()) {
                    recalibratedSynapses = inPlaceUpdated.get();
                } else {
                    List<Synapse> allSynapses = associativeRepository.loadAllSynapses();
                    List<Synapse> recalibrated = new ArrayList<>();
                    for (Synapse s : allSynapses) {
                        if (hubUnitIds.contains(s.fromUnitId()) || hubUnitIds.contains(s.toUnitId())) {
                            continue;
                        }
                        MemoryUnit from = unitsById.get(s.fromUnitId());
                        MemoryUnit to = unitsById.get(s.toUnitId());
                        if (from == null || to == null) {
                            continue;
                        }
                        double boost = relationRecalibrationBoost(s.relationKind());
                        double freshWeight = clampWeight(
                                AssociativeMemoryEngine.directedWeight(
                                        s.coActivationCount(), from.occurrenceCount(), to.occurrenceCount(), globalDocs
                                ) * boost
                        );
                        if (freshWeight >= MIN_PRUNE_WEIGHT && Math.abs(freshWeight - s.weight()) >= 0.005) {
                            recalibrated.add(new Synapse(
                                    s.fromUnitId(), s.toUnitId(), s.relationKind(),
                                    freshWeight, s.coActivationCount(), s.lastStrengthenedAt()
                            ));
                        }
                    }
                    if (!recalibrated.isEmpty()) {
                        associativeRepository.upsertIncremental(List.of(), recalibrated, List.of());
                        recalibratedSynapses = recalibrated.size();
                    }
                }

                prunedSynapses = associativeRepository.pruneHubAndWeakSynapses(
                        hubUnitIds, MIN_PRUNE_WEIGHT, MAX_OUTGOING_PER_UNIT
                );
                storageCompacted = associativeRepository.compactStorage();
            }

            // 7. Advance compaction watermark atomically
            Instant maxBatchLearnedAt = batch.stream()
                    .map(MemoryEvent::learnedAt)
                    .max(Comparator.naturalOrder())
                    .orElse(previousState.lastProcessedLearnedAt());
            Instant newWatermark = maxInstant(previousState.lastProcessedLearnedAt(), maxBatchLearnedAt);
            CompactionState nextState = new CompactionState(
                    newWatermark,
                    now,
                    major ? now : previousState.lastMajorAt(),
                    previousState.runsCount() + 1
            );
            associativeRepository.saveCompactionState(nextState);

            long elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L;
            return new ConsolidationReport(
                    namespace,
                    major,
                    batch.size(),
                    backfilled,
                    temporalSynapses.size(),
                    correctionSynapses.size(),
                    recalibratedSynapses,
                    prunedSynapses,
                    orphanPostingsRemoved,
                    storageCompacted,
                    newWatermark,
                    elapsedMs
            );
        } finally {
            running.set(false);
        }
    }

    private List<Synapse> buildWovenSynapses(
            Map<String, Long> edgeCounts,
            Map<String, Double> boostByEdge,
            String relationKind,
            Map<String, MemoryUnit> unitsById,
            long totalDocs,
            Instant now
    ) throws IOException {
        if (edgeCounts.isEmpty()) {
            return List.of();
        }
        Set<String> touchedUnitIds = new LinkedHashSet<>();
        for (String key : edgeCounts.keySet()) {
            String[] parts = key.split("->", 2);
            touchedUnitIds.add(parts[0]);
            touchedUnitIds.add(parts[1]);
        }
        Map<String, Synapse> existingMap = new HashMap<>();
        for (Synapse existing : associativeRepository.findSynapsesBetween(touchedUnitIds, relationKind)) {
            existingMap.put(existing.fromUnitId() + "->" + existing.toUnitId(), existing);
        }

        List<Synapse> synapses = new ArrayList<>(edgeCounts.size());
        for (Map.Entry<String, Long> entry : edgeCounts.entrySet()) {
            String key = entry.getKey();
            String[] parts = key.split("->", 2);
            MemoryUnit from = unitsById.get(parts[0]);
            MemoryUnit to = unitsById.get(parts[1]);
            if (from == null || to == null) {
                continue;
            }
            Synapse prev = existingMap.get(key);
            long coCount = prev == null ? entry.getValue() : Math.max(prev.coActivationCount(), entry.getValue());
            double boost = boostByEdge.getOrDefault(key, 1.0);
            double weight = clampWeight(
                    AssociativeMemoryEngine.directedWeight(coCount, from.occurrenceCount(), to.occurrenceCount(), totalDocs) * boost
            );
            synapses.add(new Synapse(from.id(), to.id(), relationKind, weight, coCount, now));
        }
        return synapses;
    }

    private static void accumulateBridges(
            List<String> sourceUnits,
            List<String> targetUnits,
            double forwardBoost,
            double backwardBoost,
            Map<String, Long> counts,
            Map<String, Double> boosts
    ) {
        if (sourceUnits.isEmpty() || targetUnits.isEmpty()) {
            return;
        }
        for (String from : sourceUnits) {
            for (String to : targetUnits) {
                if (from.equals(to)) {
                    continue;
                }
                String fwdKey = from + "->" + to;
                counts.merge(fwdKey, 1L, Long::sum);
                boosts.merge(fwdKey, forwardBoost, Math::max);

                String bwdKey = to + "->" + from;
                counts.merge(bwdKey, 1L, Long::sum);
                boosts.merge(bwdKey, backwardBoost, Math::max);
            }
        }
    }

    private static List<String> topNonHubUnits(
            List<EngramPosting> postings,
            Map<String, MemoryUnit> unitsById,
            long totalDocs
    ) {
        if (postings == null || postings.isEmpty()) {
            return List.of();
        }
        return postings.stream()
                .sorted(Comparator.comparingDouble(EngramPosting::strength).reversed())
                .map(EngramPosting::unitId)
                .filter(uid -> {
                    MemoryUnit unit = unitsById.get(uid);
                    return unit != null && !AssociativeMemoryEngine.isHub(unit, totalDocs);
                })
                .distinct()
                .limit(MAX_BRIDGE_UNITS_PER_EVENT)
                .toList();
    }

    private static double relationRecalibrationBoost(String relationKind) {
        if (Synapse.RELATION_CORRECTION.equals(relationKind)) {
            return CORRECTION_FORWARD_BOOST;
        }
        if (Synapse.RELATION_TEMPORAL.equals(relationKind)) {
            return TEMPORAL_FORWARD_BOOST;
        }
        return 1.0;
    }

    private static double clampWeight(double raw) {
        return Math.max(0.02, Math.min(0.99, raw));
    }

    private static Instant maxInstant(Instant a, Instant b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isAfter(b) ? a : b;
    }
}
