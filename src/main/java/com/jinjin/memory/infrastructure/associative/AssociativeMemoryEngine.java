package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.AssociativeRecallResult;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.associative.AssociativeScoring.DirectedEdge;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository.EngramPosting;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository.ScoredEventId;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository.SpreadQuery;
import com.jinjin.memory.infrastructure.util.SnowflakeIdGenerator;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Database-native sparse associative memory engine.
 * Combines lossless persistent inverted postings (Unit -> Event) with directed PMI/conditional-probability
 * synapse spreading, hub suppression, lock-free read hot paths, and fast/deep recall modes.
 */
public class AssociativeMemoryEngine {
    private static final Logger LOGGER = Logger.getLogger(AssociativeMemoryEngine.class.getName());
    private static final long TOUCH_FLUSH_DELAY_MS = 2_000L;
    private static final int TOUCH_FLUSH_BATCH_THRESHOLD = 128;
    private static final ScheduledExecutorService TOUCH_FLUSHER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "chrono-assoc-touch-flusher");
        t.setDaemon(true);
        return t;
    });

    public enum RecallMode {
        FAST(2, 0.08, 10, 36, 0.72, 0.72, 0.015, 0.03, 400),
        DEEP(3, 0.03, 20, 64, 0.76, 0.75, 0.004, 0.012, 800);

        final int hops;
        final double minSynapseWeight;
        final int limitPerUnit;
        final int activeUnitLimit;
        final double selfDecay;
        final double spreadFactor;
        final double minPropagation;
        final double minRecallScore;
        final int postingCapPerUnit;

        RecallMode(
                int hops,
                double minSynapseWeight,
                int limitPerUnit,
                int activeUnitLimit,
                double selfDecay,
                double spreadFactor,
                double minPropagation,
                double minRecallScore,
                int postingCapPerUnit
        ) {
            this.hops = hops;
            this.minSynapseWeight = minSynapseWeight;
            this.limitPerUnit = limitPerUnit;
            this.activeUnitLimit = activeUnitLimit;
            this.selfDecay = selfDecay;
            this.spreadFactor = spreadFactor;
            this.minPropagation = minPropagation;
            this.minRecallScore = minRecallScore;
            this.postingCapPerUnit = postingCapPerUnit;
        }

        public SpreadQuery toSpreadQuery(
                Map<String, Double> seedActivations,
                long totalDocs,
                Set<String> relationKinds,
                int resultLimit
        ) {
            return new SpreadQuery(
                    seedActivations,
                    totalDocs,
                    hops,
                    relationKinds,
                    minSynapseWeight,
                    limitPerUnit,
                    activeUnitLimit,
                    selfDecay,
                    spreadFactor,
                    minPropagation,
                    postingCapPerUnit,
                    resultLimit
            );
        }
    }

    public record AssociativeCandidate(
            String eventId,
            double score,
            List<String> seedLabels,
            List<String> activatedLabels,
            List<String> path,
            String reason
    ) {
    }

    public record ResolvedSeeds(
            long totalDocs,
            Map<String, Double> activations,
            List<String> seedLabels,
            Map<String, MemoryUnit> knownUnitsById
    ) {
        public boolean isEmpty() {
            return activations == null || activations.isEmpty();
        }
    }

    private static final int EVENT_LOCK_STRIPES = 64;

    private final AssociativeMemoryRepository repository;
    private final SparseUnitEncoder encoder;
    private final SnowflakeIdGenerator idGenerator = SnowflakeIdGenerator.defaultGenerator();
    private final ConcurrentHashMap<String, LongAdder> pendingTouches = new ConcurrentHashMap<>();
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final Object[] eventLocks = createEventLocks();

    public AssociativeMemoryEngine(AssociativeMemoryRepository repository, SparseUnitEncoder encoder) {
        this.repository = repository;
        this.encoder = encoder;
    }

    /**
     * Pure incremental idempotent write: encodes a single event into sparse units, directed CO_OCCUR synapses,
     * and inverted postings without scanning existing memories or rewriting full tables.
     * If the event already has postings in the repository, this call is a strict no-op so retries/compaction
     * never double-count unit occurrence frequencies or co-activation weights.
     */
    public void learn(MemoryEvent record) throws IOException {
        if (record == null || record.deleted() || record.id() == null || record.id().isBlank()) {
            return;
        }
        synchronized (eventLock(record.id())) {
            if (repository.hasEngram(record.id())) {
                return;
            }
            List<EncodedUnit> encoded = encoder.encodeRecord(record);
            if (encoded.isEmpty()) {
                return;
            }

            long totalDocs = repository.countEngrams() + 1;
            Instant now = Instant.now();

            Map<String, EncodedUnit> byNormLabel = new LinkedHashMap<>();
            for (EncodedUnit item : encoded) {
                byNormLabel.put(TextNormalizer.normalize(item.label()), item);
            }

            Map<String, MemoryUnit> existingByNorm = new HashMap<>();
            for (MemoryUnit existing : repository.findUnitsByNormalizedLabels(byNormLabel.keySet())) {
                existingByNorm.put(TextNormalizer.normalize(existing.label()), existing);
            }

            List<MemoryUnit> updatedUnits = new ArrayList<>(byNormLabel.size());
            Map<String, MemoryUnit> unitById = new LinkedHashMap<>();
            List<String> nonHubIds = new ArrayList<>();
            double normSq = 0.0;
            Map<String, Double> strengthByUnitId = new LinkedHashMap<>();

            for (Map.Entry<String, EncodedUnit> entry : byNormLabel.entrySet()) {
                String normLabel = entry.getKey();
                EncodedUnit value = entry.getValue();
                MemoryUnit unit = mergeEncodedUnit(existingByNorm.get(normLabel), value, now);
                updatedUnits.add(unit);
                unitById.put(unit.id(), unit);
                strengthByUnitId.put(unit.id(), value.strength());
                normSq += value.strength() * value.strength();

                if (!AssociativeScoring.isHub(unit, totalDocs)) {
                    nonHubIds.add(unit.id());
                }
            }

            double engramNorm = Math.sqrt(Math.max(normSq, 1e-4));
            List<EngramPosting> postings = new ArrayList<>(strengthByUnitId.size());
            for (Map.Entry<String, Double> entry : strengthByUnitId.entrySet()) {
                postings.add(new EngramPosting(entry.getKey(), record.id(), entry.getValue(), engramNorm));
            }

            List<Synapse> updatedSynapses = buildIncrementalDirectedSynapses(nonHubIds, unitById, totalDocs, now);
            repository.upsertIncremental(updatedUnits, updatedSynapses, postings);
        }
    }

    /**
     * Batch incremental learn (used by seeding utilities).
     */
    public void learn(List<MemoryEvent> records) throws IOException {
        if (records == null || records.isEmpty()) {
            return;
        }
        if (records.size() == 1) {
            learn(records.getFirst());
            return;
        }
        for (MemoryEvent record : records) {
            learn(record);
        }
    }

    /**
     * Removes postings for a soft-deleted event so deleted facts stop appearing in associative recall.
     */
    public void forgetEvent(String eventId) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        synchronized (eventLock(eventId)) {
            repository.deletePostingsForEvent(eventId);
        }
    }

    private Object eventLock(String eventId) {
        return eventLocks[Math.floorMod(eventId.hashCode(), eventLocks.length)];
    }

    private static Object[] createEventLocks() {
        Object[] locks = new Object[EVENT_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    /**
     * Full in-memory build and atomic snapshot write (used by CLI relearn / offline consolidation).
     */
    public int rebuild(List<MemoryEvent> records, ProgressListener listener) throws IOException {
        if (records == null || records.isEmpty()) {
            repository.replaceAll(List.of(), List.of(), List.of());
            return 0;
        }
        List<MemoryEvent> active = records.stream().filter(r -> r != null && !r.deleted()).toList();
        long totalDocs = Math.max(1L, active.size());
        Instant now = Instant.now();

        Map<String, MemoryUnit> unitsByNorm = new LinkedHashMap<>();
        Map<String, MemoryUnit> unitsById = new LinkedHashMap<>();
        List<List<String>> eventUnitLists = new ArrayList<>(active.size());
        List<EngramPosting> postings = new ArrayList<>(active.size() * 6);

        int done = 0;
        for (MemoryEvent record : active) {
            List<EncodedUnit> encoded = encoder.encodeRecord(record);
            if (!encoded.isEmpty()) {
                double normSq = 0.0;
                List<String> unitIds = new ArrayList<>(encoded.size());
                List<Double> strengths = new ArrayList<>(encoded.size());
                for (EncodedUnit value : encoded) {
                    String norm = TextNormalizer.normalize(value.label());
                    MemoryUnit unit = mergeEncodedUnit(unitsByNorm.get(norm), value, now);
                    unitsByNorm.put(norm, unit);
                    unitsById.put(unit.id(), unit);
                    unitIds.add(unit.id());
                    strengths.add(value.strength());
                    normSq += value.strength() * value.strength();
                }
                double norm = Math.sqrt(Math.max(normSq, 1e-4));
                for (int i = 0; i < unitIds.size(); i++) {
                    postings.add(new EngramPosting(unitIds.get(i), record.id(), strengths.get(i), norm));
                }
                eventUnitLists.add(unitIds);
            }
            done++;
            if (listener != null && (done == active.size() || done % 5_000 == 0)) {
                listener.onProgress(done, active.size());
            }
        }

        // Second pass: count co-occurrences only between non-hub units and compute directed PMI weights
        Map<DirectedEdge, Long> coCounts = new HashMap<>();
        for (List<String> unitIds : eventUnitLists) {
            List<String> filtered = unitIds.stream()
                    .distinct()
                    .filter(id -> !AssociativeScoring.isHub(unitsById.get(id), totalDocs))
                    .toList();
            for (int i = 0; i < filtered.size(); i++) {
                String fromId = filtered.get(i);
                for (int j = 0; j < filtered.size(); j++) {
                    if (i == j) {
                        continue;
                    }
                    coCounts.merge(new DirectedEdge(fromId, filtered.get(j)), 1L, Long::sum);
                }
            }
        }

        List<Synapse> rawSynapses = new ArrayList<>();
        for (Map.Entry<DirectedEdge, Long> entry : coCounts.entrySet()) {
            DirectedEdge edge = entry.getKey();
            MemoryUnit from = unitsById.get(edge.fromUnitId());
            MemoryUnit to = unitsById.get(edge.toUnitId());
            if (from == null || to == null) {
                continue;
            }
            long coCount = entry.getValue();
            double weight = AssociativeScoring.directedWeight(coCount, from.occurrenceCount(), to.occurrenceCount(), totalDocs);
            if (weight < AssociativeScoring.DEFAULT_MIN_SYNAPSE_WEIGHT) {
                continue;
            }
            rawSynapses.add(new Synapse(from.id(), to.id(), Synapse.RELATION_CO_OCCUR, weight, coCount, now));
        }

        List<Synapse> synapses = AssociativeScoring.capOutgoingSynapses(
                rawSynapses, AssociativeScoring.DEFAULT_MAX_OUTGOING_PER_UNIT
        );
        repository.replaceAll(List.copyOf(unitsById.values()), synapses, postings);
        return eventUnitLists.size();
    }

    private MemoryUnit mergeEncodedUnit(MemoryUnit existing, EncodedUnit incoming, Instant now) {
        if (existing == null) {
            return new MemoryUnit(
                    idGenerator.nextIdString(),
                    incoming.type(),
                    incoming.label(),
                    1L,
                    0L,
                    0.45,
                    now,
                    now
            );
        }
        long occurrences = existing.occurrenceCount() + 1;
        return new MemoryUnit(
                existing.id(),
                AssociativeScoring.preferredType(existing.type(), incoming.type()),
                existing.label(),
                occurrences,
                existing.activationCount(),
                AssociativeScoring.stabilityForDocFreq(occurrences),
                existing.createdAt(),
                existing.lastActivatedAt()
        );
    }

    /**
     * Primary indexed associative retrieval returning scored event IDs and explainable spreading paths.
     */
    public List<AssociativeCandidate> recallCandidates(String query, int limit, RecallMode mode) throws IOException {
        return recallCandidates(query, limit, mode, Set.of());
    }

    public List<AssociativeCandidate> recallCandidates(
            String query,
            int limit,
            RecallMode mode,
            Set<String> relationKinds
    ) throws IOException {
        return recallCandidates(query, List.of(), limit, mode, relationKinds);
    }

    public List<AssociativeCandidate> recallCandidates(
            String query,
            List<String> explicitEntities,
            int limit,
            RecallMode mode,
            Set<String> relationKinds
    ) throws IOException {
        if (limit <= 0) {
            return List.of();
        }
        ResolvedSeeds resolved = resolveSeeds(query, explicitEntities);
        if (resolved.isEmpty()) {
            return List.of();
        }
        return recallCandidates(resolved, limit, mode, relationKinds);
    }

    /**
     * AUTO-mode recall: resolves seed units once, executes FAST 2-hop spreading, and only escalates
     * to DEEP 3-hop spreading reusing the exact same seeds when FAST hits are below topK.
     */
    public List<AssociativeCandidate> recallCandidatesAuto(
            String query,
            List<String> explicitEntities,
            int topK,
            int candidateLimit,
            Set<String> relationKinds
    ) throws IOException {
        if (candidateLimit <= 0) {
            return List.of();
        }
        ResolvedSeeds resolved = resolveSeeds(query, explicitEntities);
        if (resolved.isEmpty()) {
            return List.of();
        }
        List<AssociativeCandidate> fastHits = recallCandidates(resolved, candidateLimit, RecallMode.FAST, relationKinds);
        if (fastHits.size() >= Math.max(1, topK)) {
            return fastHits;
        }
        Map<String, AssociativeCandidate> merged = new LinkedHashMap<>();
        for (AssociativeCandidate hit : fastHits) {
            merged.put(hit.eventId(), hit);
        }
        for (AssociativeCandidate hit : recallCandidates(resolved, candidateLimit, RecallMode.DEEP, relationKinds)) {
            merged.putIfAbsent(hit.eventId(), hit);
        }
        return List.copyOf(merged.values());
    }

    /**
     * Resolves natural-language cue and explicit entity cues into initial IDF-weighted seed unit activations.
     */
    public ResolvedSeeds resolveSeeds(String query, List<String> explicitEntities) throws IOException {
        boolean hasQuery = query != null && !query.isBlank();
        boolean hasEntities = explicitEntities != null && !explicitEntities.isEmpty();
        if (!hasQuery && !hasEntities) {
            return new ResolvedSeeds(0L, Map.of(), List.of(), Map.of());
        }
        long totalDocs = repository.countEngrams();
        if (totalDocs == 0) {
            return new ResolvedSeeds(0L, Map.of(), List.of(), Map.of());
        }

        LinkedHashSet<String> queryTerms = new LinkedHashSet<>();
        if (hasQuery) {
            queryTerms.addAll(encoder.extractQueryTerms(query));
        }
        Set<String> explicitNormLabels = new LinkedHashSet<>();
        if (hasEntities) {
            for (String entity : explicitEntities) {
                String norm = TextNormalizer.normalize(entity);
                if (norm.length() >= 2) {
                    explicitNormLabels.add(norm);
                    queryTerms.add(norm);
                }
            }
        }

        String effectiveQuery = hasQuery ? query : String.join(" ", explicitEntities);
        String normalizedCue = TextNormalizer.normalize(effectiveQuery);

        Map<String, MemoryUnit> unitsByNorm = new LinkedHashMap<>();
        Map<String, MemoryUnit> knownUnitsById = new HashMap<>();
        if (!explicitNormLabels.isEmpty()) {
            for (MemoryUnit unit : repository.findUnitsByNormalizedLabels(explicitNormLabels)) {
                unitsByNorm.put(TextNormalizer.normalize(unit.label()), unit);
                knownUnitsById.put(unit.id(), unit);
            }
        }
        for (MemoryUnit unit : repository.searchUnitsByCue(normalizedCue, queryTerms, 36)) {
            unitsByNorm.putIfAbsent(TextNormalizer.normalize(unit.label()), unit);
            knownUnitsById.putIfAbsent(unit.id(), unit);
        }
        if (unitsByNorm.isEmpty()) {
            return new ResolvedSeeds(totalDocs, Map.of(), List.of(), Map.of());
        }

        List<MemoryUnit> candidateUnits = List.copyOf(unitsByNorm.values());
        Map<String, Double> activations = new LinkedHashMap<>();
        List<String> seedLabels = new ArrayList<>();

        // 1. Inject explicit caller-specified multi-entity seeds at high priority
        for (String norm : explicitNormLabels) {
            MemoryUnit unit = unitsByNorm.get(norm);
            if (unit == null) {
                continue;
            }
            double initAct = 1.10 * AssociativeScoring.idfRarity(unit.occurrenceCount(), totalDocs);
            if (initAct >= 0.02) {
                activations.merge(unit.id(), initAct, Math::max);
                seedLabels.add(unit.label());
            }
        }

        // 2. Inject natural-language cue seeds
        if (hasQuery) {
            List<EncodedUnit> scoredSeeds = encoder.scoreSeedUnits(query, candidateUnits);
            for (EncodedUnit seed : scoredSeeds) {
                MemoryUnit unit = unitsByNorm.get(TextNormalizer.normalize(seed.label()));
                if (unit == null) {
                    continue;
                }
                double initAct = seed.strength() * AssociativeScoring.idfRarity(unit.occurrenceCount(), totalDocs);
                if (initAct >= 0.02) {
                    activations.merge(unit.id(), initAct, Math::max);
                    seedLabels.add(unit.label());
                }
            }
        }
        return new ResolvedSeeds(totalDocs, activations, seedLabels, knownUnitsById);
    }

    public List<AssociativeCandidate> recallCandidates(
            ResolvedSeeds resolved,
            int limit,
            RecallMode mode,
            Set<String> relationKinds
    ) throws IOException {
        if (resolved == null || resolved.isEmpty() || limit <= 0) {
            return List.of();
        }
        RecallMode effectiveMode = mode == null ? RecallMode.FAST : mode;
        long totalDocs = resolved.totalDocs();
        Map<String, Double> activations = new LinkedHashMap<>(resolved.activations());
        Map<String, MemoryUnit> knownUnitsById = new HashMap<>(resolved.knownUnitsById());

        // Fast-path: single database round-trip (PostgreSQL WITH RECURSIVE CTE + bounded LATERAL postings)
        int fetchLimit = Math.max(limit * 2, 16);
        Optional<List<ScoredEventId>> fastPath = repository.spreadAndScoreBySeeds(
                effectiveMode.toSpreadQuery(activations, totalDocs, relationKinds, fetchLimit)
        );

        List<ScoredEventId> scoredEvents;
        if (fastPath.isPresent()) {
            scoredEvents = fastPath.get();
        } else {
            // Fallback: iterative hop-by-hop spreading + inverted posting aggregation
            for (int round = 0; round < effectiveMode.hops; round++) {
                activations = spreadOneHop(activations, knownUnitsById, totalDocs, effectiveMode, relationKinds);
                if (activations.isEmpty()) {
                    break;
                }
            }
            if (activations.isEmpty()) {
                return List.of();
            }
            scoredEvents = repository.scoreEngramsByUnits(activations, fetchLimit);
        }
        if (scoredEvents.isEmpty()) {
            return List.of();
        }

        // Load labels for any matched unit IDs not yet in cache
        Set<String> missingIds = new LinkedHashSet<>();
        for (ScoredEventId hit : scoredEvents) {
            for (String uid : hit.matchedUnitIds()) {
                if (!knownUnitsById.containsKey(uid)) {
                    missingIds.add(uid);
                }
            }
        }
        if (!missingIds.isEmpty()) {
            knownUnitsById.putAll(repository.findUnitsByIds(missingIds));
        }

        List<String> distinctSeeds = resolved.seedLabels().stream().distinct().limit(4).toList();
        List<AssociativeCandidate> results = new ArrayList<>();
        for (ScoredEventId hit : scoredEvents) {
            if (hit.score() < effectiveMode.minRecallScore) {
                continue;
            }
            List<MemoryUnit> matchedUnits = hit.matchedUnitIds().stream()
                    .map(knownUnitsById::get)
                    .filter(u -> u != null)
                    .toList();
            List<String> activatedLabels = matchedUnits.stream()
                    .map(MemoryUnit::label)
                    .distinct()
                    .limit(8)
                    .toList();
            List<String> path = matchedUnits.stream()
                    .sorted(Comparator.comparingInt(u -> AssociativeScoring.typeOrder(u.type())))
                    .map(MemoryUnit::label)
                    .distinct()
                    .limit(6)
                    .toList();
            String reason = "稀疏联想(" + (effectiveMode == RecallMode.DEEP ? "深度" : "快速") + ")：线索「"
                    + String.join("、", distinctSeeds)
                    + "」→ 激活「" + String.join("、", activatedLabels) + "」";
            results.add(new AssociativeCandidate(hit.eventId(), hit.score(), distinctSeeds, activatedLabels, path, reason));
            if (results.size() >= limit) {
                break;
            }
        }

        // Lock-free async coalesced plasticity bump (zero DB/file writes on the recall hot path)
        if (!results.isEmpty()) {
            List<String> topUnitIds = scoredEvents.getFirst().matchedUnitIds().stream()
                    .limit(8)
                    .toList();
            recordAsyncUnitTouches(topUnitIds);
        }
        return results;
    }

    /**
     * Flushes any coalesced read-path unit activation counts to the repository immediately.
     */
    public int flushPendingTouches() {
        if (pendingTouches.isEmpty()) {
            return 0;
        }
        Map<String, Long> snapshot = new LinkedHashMap<>();
        for (String key : List.copyOf(pendingTouches.keySet())) {
            LongAdder adder = pendingTouches.remove(key);
            if (adder != null) {
                long delta = adder.sum();
                if (delta > 0L) {
                    snapshot.put(key, delta);
                }
            }
        }
        if (snapshot.isEmpty()) {
            return 0;
        }
        try {
            repository.touchActivatedUnitCounts(snapshot, Instant.now());
            return snapshot.size();
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "异步刷盘 assoc_units 激活统计失败: " + e.getMessage(), e);
            return 0;
        }
    }

    public int pendingTouchCount() {
        return pendingTouches.size();
    }

    private void recordAsyncUnitTouches(Collection<String> unitIds) {
        if (unitIds == null || unitIds.isEmpty()) {
            return;
        }
        for (String uid : unitIds) {
            if (uid != null && !uid.isBlank()) {
                pendingTouches.computeIfAbsent(uid, ignored -> new LongAdder()).increment();
            }
        }
        long delayMs = pendingTouches.size() >= TOUCH_FLUSH_BATCH_THRESHOLD ? 0L : TOUCH_FLUSH_DELAY_MS;
        if (flushScheduled.compareAndSet(false, true)) {
            TOUCH_FLUSHER.schedule(() -> {
                try {
                    flushPendingTouches();
                } finally {
                    flushScheduled.set(false);
                    if (!pendingTouches.isEmpty() && flushScheduled.compareAndSet(false, true)) {
                        TOUCH_FLUSHER.schedule(() -> {
                            try {
                                flushPendingTouches();
                            } finally {
                                flushScheduled.set(false);
                            }
                        }, TOUCH_FLUSH_DELAY_MS, TimeUnit.MILLISECONDS);
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * CLI-compatible associative recall resolving candidates against active MemoryEvent records.
     */
    public List<AssociativeRecallResult> recall(String query, List<MemoryEvent> records, int limit) throws IOException {
        ResolvedSeeds resolved = resolveSeeds(query, List.of());
        if (resolved.isEmpty()) {
            return List.of();
        }
        List<AssociativeCandidate> candidates = recallCandidates(resolved, limit, RecallMode.FAST, Set.of());
        if (candidates.isEmpty()) {
            // Auto-escalate to DEEP mode reusing already-resolved seeds
            candidates = recallCandidates(resolved, limit, RecallMode.DEEP, Set.of());
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        Map<String, MemoryEvent> recordsById = records.stream()
                .filter(r -> !r.deleted())
                .collect(Collectors.toMap(MemoryEvent::id, Function.identity(), (left, right) -> left));

        List<AssociativeRecallResult> results = new ArrayList<>();
        for (AssociativeCandidate candidate : candidates) {
            MemoryEvent event = recordsById.get(candidate.eventId());
            if (event == null) {
                continue;
            }
            results.add(new AssociativeRecallResult(
                    event,
                    candidate.score(),
                    candidate.seedLabels(),
                    candidate.activatedLabels(),
                    candidate.path(),
                    candidate.reason()
            ));
            if (results.size() >= limit) {
                break;
            }
        }
        return results;
    }

    public boolean hasIndex() throws IOException {
        return repository.countEngrams() > 0;
    }

    public AssociativeMemoryStats stats() throws IOException {
        return repository.stats();
    }

    private Map<String, Double> spreadOneHop(
            Map<String, Double> current,
            Map<String, MemoryUnit> knownUnitsById,
            long totalDocs,
            RecallMode mode,
            Set<String> relationKinds
    ) throws IOException {
        Map<String, Double> next = new HashMap<>();
        current.forEach((uid, act) -> next.merge(uid, act * mode.selfDecay, Double::sum));

        List<String> frontier = current.keySet().stream()
                .filter(uid -> {
                    MemoryUnit unit = knownUnitsById.get(uid);
                    return unit == null || !AssociativeScoring.isHub(unit, totalDocs);
                })
                .toList();
        if (frontier.isEmpty()) {
            return topKCap(next, mode.activeUnitLimit);
        }

        List<Synapse> outgoing = repository.findOutgoingSynapses(
                frontier,
                relationKinds,
                mode.minSynapseWeight,
                mode.limitPerUnit
        );
        if (outgoing.isEmpty()) {
            return topKCap(next, mode.activeUnitLimit);
        }

        Set<String> missingTargetIds = new LinkedHashSet<>();
        for (Synapse synapse : outgoing) {
            if (!knownUnitsById.containsKey(synapse.toUnitId())) {
                missingTargetIds.add(synapse.toUnitId());
            }
        }
        if (!missingTargetIds.isEmpty()) {
            knownUnitsById.putAll(repository.findUnitsByIds(missingTargetIds));
        }

        for (Synapse synapse : outgoing) {
            MemoryUnit target = knownUnitsById.get(synapse.toUnitId());
            if (target == null || AssociativeScoring.isHub(target, totalDocs)) {
                continue;
            }
            double sourceAct = current.getOrDefault(synapse.fromUnitId(), 0.0);
            double contribution = sourceAct
                    * synapse.weight()
                    * mode.spreadFactor
                    * AssociativeScoring.idfRarity(target.occurrenceCount(), totalDocs)
                    * AssociativeScoring.typeConductivity(target.type());
            if (contribution >= mode.minPropagation) {
                next.merge(target.id(), contribution, Double::sum);
            }
        }
        return topKCap(next, mode.activeUnitLimit);
    }

    private List<Synapse> buildIncrementalDirectedSynapses(
            List<String> nonHubIds,
            Map<String, MemoryUnit> unitById,
            long totalDocs,
            Instant now
    ) throws IOException {
        if (nonHubIds.size() < 2) {
            return List.of();
        }
        Map<DirectedEdge, Synapse> existingMap = new HashMap<>();
        for (Synapse s : repository.findSynapsesBetween(nonHubIds, Synapse.RELATION_CO_OCCUR)) {
            existingMap.put(DirectedEdge.of(s), s);
        }

        List<Synapse> updated = new ArrayList<>(nonHubIds.size() * (nonHubIds.size() - 1));
        for (int i = 0; i < nonHubIds.size(); i++) {
            String fromId = nonHubIds.get(i);
            MemoryUnit fromUnit = unitById.get(fromId);
            for (int j = 0; j < nonHubIds.size(); j++) {
                if (i == j) {
                    continue;
                }
                String toId = nonHubIds.get(j);
                MemoryUnit toUnit = unitById.get(toId);
                Synapse prev = existingMap.get(new DirectedEdge(fromId, toId));
                long coCount = prev == null ? 1L : prev.coActivationCount() + 1L;
                double weight = AssociativeScoring.directedWeight(
                        coCount, fromUnit.occurrenceCount(), toUnit.occurrenceCount(), totalDocs
                );
                updated.add(new Synapse(fromId, toId, Synapse.RELATION_CO_OCCUR, weight, coCount, now));
            }
        }
        return updated;
    }

    /**
     * Delegates to {@link AssociativeScoring#directedWeight(long, long, long, long)}.
     */
    static double directedWeight(long coCount, long fromDocFreq, long toDocFreq, long totalDocs) {
        return AssociativeScoring.directedWeight(coCount, fromDocFreq, toDocFreq, totalDocs);
    }

    /**
     * Delegates to {@link AssociativeScoring#isHub(MemoryUnit, long)}.
     */
    public static boolean isHub(MemoryUnit unit, long totalDocs) {
        return AssociativeScoring.isHub(unit, totalDocs);
    }

    private static Map<String, Double> topKCap(Map<String, Double> scores, int limit) {
        return scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                .limit(limit)
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        e -> Math.min(1.5, e.getValue()),
                        (left, right) -> left,
                        LinkedHashMap::new
                ));
    }

    public interface ProgressListener {
        void onProgress(int done, int total);
    }
}
