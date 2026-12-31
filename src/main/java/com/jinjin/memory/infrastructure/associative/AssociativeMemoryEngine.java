package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.AssociativeRecallResult;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository.EngramPosting;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository.ScoredEventId;
import com.jinjin.memory.infrastructure.util.SnowflakeIdGenerator;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Database-native sparse associative memory engine.
 * Combines lossless persistent inverted postings (Unit -> Event) with directed PMI/conditional-probability
 * synapse spreading, hub suppression, and fast/deep recall modes.
 */
public class AssociativeMemoryEngine {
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

    private static final long HUB_MIN_DOC_FREQ = 20L;
    private static final double HUB_MAX_CORPUS_RATIO = 0.12;
    private static final int REBUILD_MAX_OUTGOING_PER_UNIT = 64;

    private final AssociativeMemoryRepository repository;
    private final SparseUnitEncoder encoder;
    private final SnowflakeIdGenerator idGenerator = SnowflakeIdGenerator.defaultGenerator();

    public AssociativeMemoryEngine(AssociativeMemoryRepository repository, SparseUnitEncoder encoder) {
        this.repository = repository;
        this.encoder = encoder;
    }

    /**
     * Pure incremental write: encodes a single event into sparse units, directed CO_OCCUR synapses,
     * and inverted postings without scanning existing memories or rewriting full tables.
     */
    public void learn(MemoryEvent record) throws IOException {
        if (record == null || record.deleted()) {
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
            MemoryUnit existing = existingByNorm.get(normLabel);
            MemoryUnit unit;
            if (existing == null) {
                unit = new MemoryUnit(
                        idGenerator.nextIdString(),
                        value.type(),
                        value.label(),
                        1L,
                        0L,
                        0.45,
                        now,
                        now
                );
            } else {
                long occurrences = existing.occurrenceCount() + 1;
                unit = new MemoryUnit(
                        existing.id(),
                        preferredType(existing.type(), value.type()),
                        existing.label(),
                        occurrences,
                        existing.activationCount(),
                        Math.min(0.99, 0.45 + Math.log1p(occurrences) / 12.0),
                        existing.createdAt(),
                        existing.lastActivatedAt()
                );
            }
            updatedUnits.add(unit);
            unitById.put(unit.id(), unit);
            strengthByUnitId.put(unit.id(), value.strength());
            normSq += value.strength() * value.strength();

            if (!isHub(unit, totalDocs)) {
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
        repository.deletePostingsForEvent(eventId);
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
                    MemoryUnit unit = unitsByNorm.get(norm);
                    if (unit == null) {
                        unit = new MemoryUnit(
                                idGenerator.nextIdString(),
                                value.type(),
                                value.label(),
                                1L,
                                0L,
                                0.45,
                                now,
                                now
                        );
                    } else {
                        long occ = unit.occurrenceCount() + 1;
                        unit = new MemoryUnit(
                                unit.id(),
                                preferredType(unit.type(), value.type()),
                                unit.label(),
                                occ,
                                unit.activationCount(),
                                Math.min(0.99, 0.45 + Math.log1p(occ) / 12.0),
                                unit.createdAt(),
                                unit.lastActivatedAt()
                        );
                    }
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
        Map<String, Long> coCounts = new HashMap<>();
        for (List<String> unitIds : eventUnitLists) {
            List<String> filtered = unitIds.stream()
                    .distinct()
                    .filter(id -> !isHub(unitsById.get(id), totalDocs))
                    .toList();
            for (int i = 0; i < filtered.size(); i++) {
                String fromId = filtered.get(i);
                for (int j = 0; j < filtered.size(); j++) {
                    if (i == j) {
                        continue;
                    }
                    String toId = filtered.get(j);
                    coCounts.merge(fromId + "->" + toId, 1L, Long::sum);
                }
            }
        }

        Map<String, List<Synapse>> outgoingByFrom = new HashMap<>();
        for (Map.Entry<String, Long> entry : coCounts.entrySet()) {
            String[] parts = entry.getKey().split("->", 2);
            MemoryUnit from = unitsById.get(parts[0]);
            MemoryUnit to = unitsById.get(parts[1]);
            if (from == null || to == null) {
                continue;
            }
            long coCount = entry.getValue();
            double weight = directedWeight(coCount, from.occurrenceCount(), to.occurrenceCount(), totalDocs);
            if (weight < 0.025) {
                continue;
            }
            outgoingByFrom.computeIfAbsent(from.id(), ignored -> new ArrayList<>())
                    .add(new Synapse(from.id(), to.id(), Synapse.RELATION_CO_OCCUR, weight, coCount, now));
        }

        List<Synapse> synapses = new ArrayList<>();
        for (List<Synapse> edges : outgoingByFrom.values()) {
            if (edges.size() > REBUILD_MAX_OUTGOING_PER_UNIT) {
                edges.sort(Comparator.comparingDouble(Synapse::weight).reversed()
                        .thenComparing(Comparator.comparingLong(Synapse::coActivationCount).reversed()));
                synapses.addAll(edges.subList(0, REBUILD_MAX_OUTGOING_PER_UNIT));
            } else {
                synapses.addAll(edges);
            }
        }

        repository.replaceAll(List.copyOf(unitsById.values()), synapses, postings);
        return eventUnitLists.size();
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
        boolean hasQuery = query != null && !query.isBlank();
        boolean hasEntities = explicitEntities != null && !explicitEntities.isEmpty();
        if ((!hasQuery && !hasEntities) || limit <= 0) {
            return List.of();
        }
        long totalDocs = repository.countEngrams();
        if (totalDocs == 0) {
            return List.of();
        }
        RecallMode effectiveMode = mode == null ? RecallMode.FAST : mode;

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
            return List.of();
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
            double initAct = 1.10 * idfRarity(unit.occurrenceCount(), totalDocs);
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
                double initAct = seed.strength() * idfRarity(unit.occurrenceCount(), totalDocs);
                if (initAct >= 0.02) {
                    activations.merge(unit.id(), initAct, Math::max);
                    seedLabels.add(unit.label());
                }
            }
        }
        if (activations.isEmpty()) {
            return List.of();
        }

        // Fast-path: single database round-trip (PostgreSQL WITH RECURSIVE CTE + inverted postings)
        int fetchLimit = Math.max(limit * 2, 16);
        java.util.Optional<List<ScoredEventId>> fastPath = repository.spreadAndScoreBySeeds(
                activations,
                totalDocs,
                effectiveMode.hops,
                relationKinds,
                effectiveMode.minSynapseWeight,
                effectiveMode.limitPerUnit,
                effectiveMode.activeUnitLimit,
                effectiveMode.selfDecay,
                effectiveMode.spreadFactor,
                effectiveMode.minPropagation,
                effectiveMode.postingCapPerUnit,
                fetchLimit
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

        List<String> distinctSeeds = seedLabels.stream().distinct().limit(4).toList();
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
                    .sorted(Comparator.comparingInt(u -> pathOrder(u.type())))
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

        // Lightweight plasticity bump on top activated units (no full rewrite, no dirty RECALL event)
        if (!results.isEmpty()) {
            Set<String> topUnitIds = scoredEvents.getFirst().matchedUnitIds().stream()
                    .limit(8)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            repository.touchActivatedUnits(topUnitIds, Instant.now());
        }
        return results;
    }

    /**
     * CLI-compatible associative recall resolving candidates against active MemoryEvent records.
     */
    public List<AssociativeRecallResult> recall(String query, List<MemoryEvent> records, int limit) throws IOException {
        List<AssociativeCandidate> candidates = recallCandidates(query, limit, RecallMode.FAST);
        if (candidates.isEmpty()) {
            // Auto-escalate to DEEP mode if FAST mode yields nothing
            candidates = recallCandidates(query, limit, RecallMode.DEEP);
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
                    return unit == null || !isHub(unit, totalDocs);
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
            if (target == null || isHub(target, totalDocs)) {
                continue;
            }
            double sourceAct = current.getOrDefault(synapse.fromUnitId(), 0.0);
            double contribution = sourceAct
                    * synapse.weight()
                    * mode.spreadFactor
                    * idfRarity(target.occurrenceCount(), totalDocs)
                    * typeConductivity(target.type());
            if (contribution >= mode.minPropagation) {
                next.merge(target.id(), contribution, Double::sum);
            }
        }
        return topKCap(next, mode.activeUnitLimit);
    }

    static double typeConductivity(MemoryUnitType type) {
        if (type == null) {
            return 0.45;
        }
        return switch (type) {
            case ENTITY -> 1.0;
            case CONCEPT -> 0.95;
            case FEATURE -> 0.45;
            case THEME -> 0.40;
            case SCHEMA -> 0.0;
        };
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
        Map<String, Synapse> existingMap = new HashMap<>();
        for (Synapse s : repository.findSynapsesBetween(nonHubIds, Synapse.RELATION_CO_OCCUR)) {
            existingMap.put(s.fromUnitId() + "->" + s.toUnitId(), s);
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
                Synapse prev = existingMap.get(fromId + "->" + toId);
                long coCount = prev == null ? 1L : prev.coActivationCount() + 1L;
                double weight = directedWeight(coCount, fromUnit.occurrenceCount(), toUnit.occurrenceCount(), totalDocs);
                updated.add(new Synapse(fromId, toId, Synapse.RELATION_CO_OCCUR, weight, coCount, now));
            }
        }
        return updated;
    }

    /**
     * Directed conditional-probability * IDF weight:
     * w(A -> B) = (coCount / (docFreq(A) + 0.8)) * (0.4 + 0.6 * normalizedIdf(B))
     * High when B specifically follows A; automatically tiny when A is a generic high-frequency term.
     */
    static double directedWeight(long coCount, long fromDocFreq, long toDocFreq, long totalDocs) {
        double condProb = (double) coCount / (Math.max(1L, fromDocFreq) + 0.8);
        double idfB = idfRarity(toDocFreq, totalDocs);
        double raw = condProb * (0.25 + 0.75 * idfB);
        return Math.max(0.02, Math.min(0.99, raw));
    }

    /**
     * Smooth IDF-like specificity in (0, 1], suppressing high-frequency terms without deleting them.
     */
    static double idfRarity(long docFreq, long totalDocs) {
        long n = Math.max(2L, totalDocs);
        long df = Math.max(1L, Math.min(docFreq, n));
        double idf = Math.log1p((double) (n + 1) / (df + 1)) / Math.log1p((double) (n + 2) / 2.0);
        return Math.max(0.15, Math.min(1.0, idf));
    }

    static boolean isHub(MemoryUnit unit, long totalDocs) {
        if (unit == null) {
            return true;
        }
        if (unit.type() == MemoryUnitType.SCHEMA) {
            return true;
        }
        return totalDocs >= 30
                && unit.occurrenceCount() >= HUB_MIN_DOC_FREQ
                && ((double) unit.occurrenceCount() / totalDocs) > HUB_MAX_CORPUS_RATIO;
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

    private static MemoryUnitType preferredType(MemoryUnitType existing, MemoryUnitType incoming) {
        return typePriority(incoming) < typePriority(existing) ? incoming : existing;
    }

    private static int typePriority(MemoryUnitType type) {
        return switch (type) {
            case ENTITY -> 0;
            case CONCEPT -> 1;
            case FEATURE -> 2;
            case THEME -> 3;
            case SCHEMA -> 4;
        };
    }

    private static int pathOrder(MemoryUnitType type) {
        return switch (type) {
            case ENTITY -> 0;
            case CONCEPT -> 1;
            case FEATURE -> 2;
            case THEME -> 3;
            case SCHEMA -> 4;
        };
    }

    public interface ProgressListener {
        void onProgress(int done, int total);
    }
}
