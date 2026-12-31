package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.application.MemoryIndexer;
import com.jinjin.memory.domain.CompactionState;
import com.jinjin.memory.domain.ConsolidationReport;
import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.associative.AssociativeScoring.DirectedEdge;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository.EngramPosting;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;
import com.jinjin.memory.infrastructure.util.EventLockRegistry;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * LSM-tree style background associative consolidation / compaction engine.
 *
 * Foreground writes remain pure O(1) incremental appends; this consolidator runs asynchronously
 * in two modes:
 * - Minor Consolidation (incremental watermark): backfills missing associative postings, timeline
 *   relations, and hierarchical graph nodes, and weaves cross-event TEMPORAL and CORRECTION synapses.
 * - Major Consolidation (full compaction): globally recalibrates directed PMI/IDF weights,
 *   strips synapses on newly-grown Hub units (preserving lossless postings), caps per-unit fan-out,
 *   removes orphan derived entries for deleted events, and compacts storage logs / degree stats.
 */
public class AssociativeConsolidator {
    public static final int DEFAULT_MINOR_BATCH_LIMIT = 500;
    public static final int MAX_BRIDGE_UNITS_PER_EVENT = 6;
    public static final int MAX_OUTGOING_PER_UNIT = AssociativeScoring.DEFAULT_MAX_OUTGOING_PER_UNIT;
    public static final double MIN_PRUNE_WEIGHT = AssociativeScoring.DEFAULT_MIN_SYNAPSE_WEIGHT;

    private static final double TEMPORAL_FORWARD_BOOST = 0.90;
    private static final double TEMPORAL_BACKWARD_BOOST = 0.65;
    private static final double CORRECTION_FORWARD_BOOST = 1.25;
    private static final double CORRECTION_BACKWARD_BOOST = 0.60;

    private final String namespace;
    private final MemoryRepository memoryRepository;
    private final MemoryTimelineRepository timelineRepository;
    private final AssociativeMemoryRepository associativeRepository;
    private final AssociativeMemoryEngine associativeEngine;
    private final MemoryIndexer graphIndexer;
    private final Runnable onGraphUpdated;
    private final int minorBatchLimit;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Runnable beforeConsolidateHook;

    public AssociativeConsolidator(
            String namespace,
            MemoryRepository memoryRepository,
            MemoryTimelineRepository timelineRepository,
            AssociativeMemoryRepository associativeRepository,
            AssociativeMemoryEngine associativeEngine
    ) {
        this(namespace, memoryRepository, timelineRepository, associativeRepository, associativeEngine,
                null, null, DEFAULT_MINOR_BATCH_LIMIT);
    }

    public AssociativeConsolidator(
            String namespace,
            MemoryRepository memoryRepository,
            MemoryTimelineRepository timelineRepository,
            AssociativeMemoryRepository associativeRepository,
            AssociativeMemoryEngine associativeEngine,
            int minorBatchLimit
    ) {
        this(namespace, memoryRepository, timelineRepository, associativeRepository, associativeEngine,
                null, null, minorBatchLimit);
    }

    public AssociativeConsolidator(
            String namespace,
            MemoryRepository memoryRepository,
            MemoryTimelineRepository timelineRepository,
            AssociativeMemoryRepository associativeRepository,
            AssociativeMemoryEngine associativeEngine,
            MemoryIndexer graphIndexer,
            Runnable onGraphUpdated
    ) {
        this(namespace, memoryRepository, timelineRepository, associativeRepository, associativeEngine,
                graphIndexer, onGraphUpdated, DEFAULT_MINOR_BATCH_LIMIT);
    }

    public AssociativeConsolidator(
            String namespace,
            MemoryRepository memoryRepository,
            MemoryTimelineRepository timelineRepository,
            AssociativeMemoryRepository associativeRepository,
            AssociativeMemoryEngine associativeEngine,
            MemoryIndexer graphIndexer,
            Runnable onGraphUpdated,
            int minorBatchLimit
    ) {
        this.namespace = (namespace == null || namespace.isBlank()) ? "default" : namespace;
        this.memoryRepository = memoryRepository;
        this.timelineRepository = timelineRepository;
        this.associativeRepository = associativeRepository;
        this.associativeEngine = associativeEngine;
        this.graphIndexer = graphIndexer;
        this.onGraphUpdated = onGraphUpdated;
        this.minorBatchLimit = Math.max(10, minorBatchLimit);
    }

    public void setBeforeConsolidateHook(Runnable beforeConsolidateHook) {
        this.beforeConsolidateHook = beforeConsolidateHook;
    }

    public ConsolidationReport consolidateMinor() throws IOException {
        return consolidate(false);
    }

    public ConsolidationReport consolidateMajor() throws IOException {
        return consolidate(true);
    }

    public int flushPendingTouches() {
        return associativeEngine.flushPendingTouches();
    }

    /**
     * Production-safe entry point for scheduled consolidation:
     * - For Minor cycles: runs watermark-incremental Minor consolidation.
     * - For Major cycles on SQL-backed repositories (PostgreSQL): drains pending Minor batches first
     *   (bounded) so TEMPORAL/CORRECTION edges stay fresh, then runs zero-heap consolidateMajorInPlace()
     *   without loading millions of MemoryEvents or MemoryUnits into JVM heap.
     * - For Major cycles on JSONL: runs full consolidate(true).
     */
    public ConsolidationReport consolidateSmart(boolean major) throws IOException {
        if (!major || !associativeRepository.supportsInPlaceMajorCompaction()) {
            return consolidate(major);
        }
        int totalScanned = 0;
        int totalBackfilled = 0;
        int totalTemporal = 0;
        int totalCorrection = 0;
        long minorElapsed = 0L;
        for (int pass = 0; pass < 8; pass++) {
            ConsolidationReport minor = consolidateMinor();
            totalScanned += minor.scannedEvents();
            totalBackfilled += minor.backfilledEvents();
            totalTemporal += minor.temporalSynapsesUpserted();
            totalCorrection += minor.correctionSynapsesUpserted();
            minorElapsed += minor.elapsedMs();
            if (minor.scannedEvents() < minorBatchLimit) {
                break;
            }
        }
        ConsolidationReport maint = consolidateMajorInPlace();
        return new ConsolidationReport(
                maint.namespace(),
                true,
                totalScanned,
                totalBackfilled,
                totalTemporal,
                totalCorrection,
                maint.recalibratedSynapses(),
                maint.prunedSynapses(),
                maint.orphanPostingsRemoved(),
                maint.storageCompacted(),
                maint.newWatermark(),
                minorElapsed + maint.elapsedMs()
        );
    }

    /**
     * Zero-full-event-load Major maintenance pass for 10M+ scale databases (after Minor watermark weaving):
     * cleans orphan postings, queries Hub IDs directly in SQL, runs in-database global weight recalibration,
     * prunes Hub/weak/excess-fan-out synapses, and compacts storage degree & engram counters with O(1) JVM heap.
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
            runBeforeConsolidateHook();
            Instant now = Instant.now();
            CompactionState previousState = associativeRepository.loadCompactionState();
            int repairedPostings = repairClaimedEventsMissingPostings();
            repairSuspectIncompleteGraphEvents();
            int orphanPostingsRemoved = associativeRepository.pruneDeletedEventPostings(Set.of());
            long globalDocs = Math.max(1L, associativeRepository.countEngrams());

            Set<String> hubUnitIds = associativeRepository.findHubUnitIds(globalDocs);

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
                    namespace, true, 0, repairedPostings, 0, 0,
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
            runBeforeConsolidateHook();
            Instant now = Instant.now();
            CompactionState previousState = associativeRepository.loadCompactionState();

            // Always heal any claimed events whose postings were corrupted/lost, plus suspect incomplete graph entries
            int preRepairedPostings = repairClaimedEventsMissingPostings();
            repairSuspectIncompleteGraphEvents();

            // 1. Select batch: watermark incremental for Minor, full active corpus for Major
            List<MemoryEvent> batch;
            List<MemoryEvent> deletedEvents = List.of();
            if (major) {
                List<MemoryEvent> allRecords = memoryRepository.load();
                batch = allRecords.stream()
                        .filter(e -> !e.deleted())
                        .sorted(Comparator.comparing(MemoryEvent::learnedAt))
                        .toList();
                deletedEvents = allRecords.stream()
                        .filter(MemoryEvent::deleted)
                        .toList();
            } else {
                batch = memoryRepository.findLearnedAfter(previousState.lastProcessedLearnedAt(), minorBatchLimit);
                if (batch.isEmpty()) {
                    long elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L;
                    return new ConsolidationReport(
                            namespace, false, 0, preRepairedPostings, 0, 0, 0, 0, 0, false,
                            previousState.lastProcessedLearnedAt(), elapsedMs
                    );
                }
            }

            Set<String> batchIds = batch.stream().map(MemoryEvent::id).collect(Collectors.toCollection(LinkedHashSet::new));

            // 2a. Backfill postings for any active event missing associative index entries (idempotent & delete-safe)
            Map<String, List<EngramPosting>> postingsByEvent = new LinkedHashMap<>(
                    associativeRepository.findPostingsByEventIds(batchIds)
            );
            int backfilled = preRepairedPostings;
            List<String> backfilledIds = new ArrayList<>();
            for (MemoryEvent event : batch) {
                if (event.deleted() || postingsByEvent.containsKey(event.id())) {
                    continue;
                }
                synchronized (EventLockRegistry.lockFor(event.id())) {
                    MemoryEvent fresh = memoryRepository.findByIds(List.of(event.id())).get(event.id());
                    if (fresh != null && !fresh.deleted()) {
                        associativeEngine.learn(fresh);
                        if (associativeRepository.hasEngram(fresh.id())) {
                            backfilled++;
                            backfilledIds.add(fresh.id());
                        }
                    }
                }
            }
            if (!backfilledIds.isEmpty()) {
                postingsByEvent.putAll(associativeRepository.findPostingsByEventIds(backfilledIds));
            }

            // 2b. Backfill missing or partial hierarchical graph TRACE nodes & links (idempotent & delete-safe)
            if (graphIndexer != null && !batch.isEmpty()) {
                Set<String> incompleteGraphIds = graphIndexer.findIncompleteIds(batch);
                int graphBackfilled = 0;
                for (MemoryEvent event : batch) {
                    if (!incompleteGraphIds.contains(event.id())) {
                        continue;
                    }
                    synchronized (EventLockRegistry.lockFor(event.id())) {
                        MemoryEvent fresh = memoryRepository.findByIds(List.of(event.id())).get(event.id());
                        if (fresh != null && !fresh.deleted()) {
                            graphBackfilled += graphIndexer.indexMissing(List.of(fresh));
                        }
                    }
                }
                if (graphBackfilled > 0 && onGraphUpdated != null) {
                    onGraphUpdated.run();
                }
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

            List<MemoryEventRelation> allRelations = timelineRepository.loadRelations();
            Set<String> existingRelationKeys = new LinkedHashSet<>();
            for (MemoryEventRelation rel : allRelations) {
                existingRelationKeys.add(rel.fromEventId() + "->" + rel.toEventId() + ":" + rel.type().name());
            }

            List<MemoryEventRelation> relevantRelations = new ArrayList<>(allRelations.stream()
                    .filter(rel -> rel.type() == EventRelationType.CORRECTS
                            || rel.type() == EventRelationType.UPDATES
                            || rel.type() == EventRelationType.CONFIRMS)
                    .filter(rel -> major || batchIds.contains(rel.fromEventId()) || batchIds.contains(rel.toEventId()))
                    .toList());

            // Repair any missing timeline relations if a foreground write crashed after durable event append
            Map<String, List<MemoryEvent>> byTopic = topicEvents.stream()
                    .filter(e -> !e.deleted() && e.topicKey() != null && !e.topicKey().isBlank())
                    .collect(Collectors.groupingBy(MemoryEvent::topicKey, LinkedHashMap::new, Collectors.toList()));
            for (List<MemoryEvent> timeline : byTopic.values()) {
                timeline.sort(Comparator.comparing(MemoryEvent::learnedAt));
                for (int i = 1; i < timeline.size(); i++) {
                    MemoryEvent prev = timeline.get(i - 1);
                    MemoryEvent curr = timeline.get(i);
                    EventRelationType relType = switch (curr.eventType()) {
                        case CONFIRMATION -> EventRelationType.CONFIRMS;
                        case CORRECTION -> EventRelationType.CORRECTS;
                        case UPDATE -> EventRelationType.UPDATES;
                        case RECALL -> EventRelationType.RECALLS;
                        default -> EventRelationType.SAME_TOPIC;
                    };
                    String relKey = prev.id() + "->" + curr.id() + ":" + relType.name();
                    if (!existingRelationKeys.contains(relKey)) {
                        MemoryEventRelation repaired = repairTimelineEdgeIfBothActive(prev, curr, relType);
                        if (repaired != null) {
                            existingRelationKeys.add(relKey);
                            if (relType == EventRelationType.CORRECTS
                                    || relType == EventRelationType.UPDATES
                                    || relType == EventRelationType.CONFIRMS) {
                                relevantRelations.add(repaired);
                            }
                        }
                    }
                }
            }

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
            Map<DirectedEdge, Long> temporalEdgeCounts = new LinkedHashMap<>();
            Map<DirectedEdge, Double> temporalBoostByEdge = new HashMap<>();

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
            Map<DirectedEdge, Long> correctionEdgeCounts = new LinkedHashMap<>();
            Map<DirectedEdge, Double> correctionBoostByEdge = new HashMap<>();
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
                for (MemoryEvent deleted : deletedEvents) {
                    timelineRepository.deleteRelationsForEvent(deleted.id());
                    if (graphIndexer != null) {
                        graphIndexer.forgetEvent(deleted.id());
                    }
                }
                if (!deletedEvents.isEmpty() && graphIndexer != null && onGraphUpdated != null) {
                    onGraphUpdated.run();
                }

                // Refresh totalDocs after orphan cleanup
                long globalDocs = Math.max(1L, associativeRepository.countEngrams());
                Set<String> hubUnitIds = unitsById.values().stream()
                        .filter(u -> AssociativeScoring.isHub(u, globalDocs))
                        .map(MemoryUnit::id)
                        .collect(Collectors.toSet());

                // Globally recalibrate weights: prefer zero-heap SQL set-based update on PostgreSQL
                Optional<Integer> inPlaceUpdated = associativeRepository.recalibrateWeightsInPlace(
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
                        double freshWeight = AssociativeScoring.clampWeight(
                                AssociativeScoring.directedWeight(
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
            Map<DirectedEdge, Long> edgeCounts,
            Map<DirectedEdge, Double> boostByEdge,
            String relationKind,
            Map<String, MemoryUnit> unitsById,
            long totalDocs,
            Instant now
    ) throws IOException {
        if (edgeCounts.isEmpty()) {
            return List.of();
        }
        Set<String> touchedUnitIds = new LinkedHashSet<>();
        for (DirectedEdge edge : edgeCounts.keySet()) {
            touchedUnitIds.add(edge.fromUnitId());
            touchedUnitIds.add(edge.toUnitId());
        }
        Map<DirectedEdge, Synapse> existingMap = new HashMap<>();
        for (Synapse existing : associativeRepository.findSynapsesBetween(touchedUnitIds, relationKind)) {
            existingMap.put(DirectedEdge.of(existing), existing);
        }

        List<Synapse> synapses = new ArrayList<>(edgeCounts.size());
        for (Map.Entry<DirectedEdge, Long> entry : edgeCounts.entrySet()) {
            DirectedEdge edge = entry.getKey();
            MemoryUnit from = unitsById.get(edge.fromUnitId());
            MemoryUnit to = unitsById.get(edge.toUnitId());
            if (from == null || to == null) {
                continue;
            }
            Synapse prev = existingMap.get(edge);
            long coCount = prev == null ? entry.getValue() : Math.max(prev.coActivationCount(), entry.getValue());
            double boost = boostByEdge.getOrDefault(edge, 1.0);
            double weight = AssociativeScoring.clampWeight(
                    AssociativeScoring.directedWeight(coCount, from.occurrenceCount(), to.occurrenceCount(), totalDocs) * boost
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
            Map<DirectedEdge, Long> counts,
            Map<DirectedEdge, Double> boosts
    ) {
        if (sourceUnits.isEmpty() || targetUnits.isEmpty()) {
            return;
        }
        for (String from : sourceUnits) {
            for (String to : targetUnits) {
                if (from.equals(to)) {
                    continue;
                }
                DirectedEdge fwd = new DirectedEdge(from, to);
                counts.merge(fwd, 1L, Long::sum);
                boosts.merge(fwd, forwardBoost, Math::max);

                DirectedEdge bwd = new DirectedEdge(to, from);
                counts.merge(bwd, 1L, Long::sum);
                boosts.merge(bwd, backwardBoost, Math::max);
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
                    return unit != null && !AssociativeScoring.isHub(unit, totalDocs);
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

    private MemoryEventRelation repairTimelineEdgeIfBothActive(
            MemoryEvent prev,
            MemoryEvent curr,
            EventRelationType relType
    ) throws IOException {
        Object lockA = EventLockRegistry.lockFor(prev.id());
        Object lockB = EventLockRegistry.lockFor(curr.id());
        Object firstLock = System.identityHashCode(lockA) <= System.identityHashCode(lockB) ? lockA : lockB;
        Object secondLock = firstLock == lockA ? lockB : lockA;
        synchronized (firstLock) {
            synchronized (secondLock) {
                Map<String, MemoryEvent> active = memoryRepository.findByIds(List.of(prev.id(), curr.id()));
                MemoryEvent freshPrev = active.get(prev.id());
                MemoryEvent freshCurr = active.get(curr.id());
                if (freshPrev == null || freshPrev.deleted() || freshCurr == null || freshCurr.deleted()) {
                    return null;
                }
                MemoryEventRelation repaired = new MemoryEventRelation(
                        "rel-repair-" + freshPrev.id() + "-" + freshCurr.id(),
                        freshCurr.topicKey(),
                        freshPrev.id(),
                        freshCurr.id(),
                        relType,
                        Math.min(freshPrev.confidence(), freshCurr.confidence())
                );
                timelineRepository.append(repaired);
                return repaired;
            }
        }
    }

    private int repairClaimedEventsMissingPostings() throws IOException {
        List<String> brokenIds = associativeRepository.findClaimedEventsMissingPostings(minorBatchLimit);
        if (brokenIds.isEmpty()) {
            return 0;
        }
        int repaired = 0;
        Map<String, MemoryEvent> activeById = memoryRepository.findByIds(brokenIds);
        for (String eventId : brokenIds) {
            if (!activeById.containsKey(eventId)) {
                continue;
            }
            synchronized (EventLockRegistry.lockFor(eventId)) {
                MemoryEvent fresh = memoryRepository.findByIds(List.of(eventId)).get(eventId);
                if (fresh != null && !fresh.deleted()) {
                    associativeEngine.learn(fresh);
                    if (associativeRepository.hasEngram(fresh.id())) {
                        repaired++;
                    }
                }
            }
        }
        return repaired;
    }

    private void repairSuspectIncompleteGraphEvents() throws IOException {
        if (graphIndexer == null) {
            return;
        }
        List<String> suspectIds = graphIndexer.findSuspectIncompleteEventIds(minorBatchLimit);
        if (suspectIds.isEmpty()) {
            return;
        }
        int repaired = 0;
        Map<String, MemoryEvent> activeById = memoryRepository.findByIds(suspectIds);
        for (String eventId : suspectIds) {
            if (!activeById.containsKey(eventId)) {
                continue;
            }
            synchronized (EventLockRegistry.lockFor(eventId)) {
                MemoryEvent fresh = memoryRepository.findByIds(List.of(eventId)).get(eventId);
                if (fresh != null && !fresh.deleted()) {
                    repaired += graphIndexer.indexMissing(List.of(fresh));
                }
            }
        }
        if (repaired > 0 && onGraphUpdated != null) {
            onGraphUpdated.run();
        }
    }

    private void runBeforeConsolidateHook() {
        Runnable hook = beforeConsolidateHook;
        if (hook != null) {
            hook.run();
        }
    }

    private static Instant maxInstant(Instant a, Instant b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isAfter(b) ? a : b;
    }
}
