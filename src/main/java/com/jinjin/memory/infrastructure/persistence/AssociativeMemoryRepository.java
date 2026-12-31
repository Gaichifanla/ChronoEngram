package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.CompactionState;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.associative.AssociativeScoring;

import java.io.IOException;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Database-native storage SPI for the sparse associative memory index.
 * Supports O(1) incremental writes, top-M directed synapse traversal, inverted Unit -> Event posting aggregation,
 * optional single-pass database-side recursive spreading, and LSM-style background consolidation / compaction operations.
 */
public interface AssociativeMemoryRepository {

    record EngramPosting(String unitId, String eventId, double strength, double engramNorm) {
    }

    record ScoredEventId(String eventId, double score, List<String> matchedUnitIds) {
    }

    /**
     * Immutable parameter object for single-round-trip multi-hop associative spreading and posting scoring.
     */
    record SpreadQuery(
            Map<String, Double> seedActivations,
            long totalDocs,
            int maxHops,
            Set<String> relationKinds,
            double minSynapseWeight,
            int limitPerUnit,
            int activeUnitLimit,
            double selfDecay,
            double spreadFactor,
            double minPropagation,
            int postingCapPerUnit,
            int resultLimit
    ) {
        public boolean hasSeeds() {
            return seedActivations != null && !seedActivations.isEmpty();
        }

        public boolean hasRelationFilter() {
            return relationKinds != null && !relationKinds.isEmpty();
        }
    }

    static Map<String, Long> countUnitIds(Collection<String> unitIds) {
        if (unitIds == null || unitIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> deltas = new LinkedHashMap<>();
        for (String id : unitIds) {
            if (id != null && !id.isBlank()) {
                deltas.merge(id, 1L, Long::sum);
            }
        }
        return deltas;
    }

    long countEngrams() throws IOException;

    AssociativeMemoryStats stats() throws IOException;

    List<MemoryUnit> findUnitsByNormalizedLabels(Collection<String> normalizedLabels) throws IOException;

    List<MemoryUnit> searchUnitsByCue(String normalizedCue, Collection<String> queryTerms, int limit) throws IOException;

    Map<String, MemoryUnit> findUnitsByIds(Collection<String> unitIds) throws IOException;

    List<Synapse> findSynapsesBetween(Collection<String> unitIds, String relationKind) throws IOException;

    List<Synapse> findOutgoingSynapses(
            Collection<String> fromUnitIds,
            Set<String> relationKinds,
            double minWeight,
            int limitPerUnit
    ) throws IOException;

    List<ScoredEventId> scoreEngramsByUnits(
            Map<String, Double> unitActivations,
            int limit
    ) throws IOException;

    /**
     * Optional fast-path: executes multi-hop directed spreading + hub suppression + top-K competitive inhibition
     * + inverted posting aggregation in a single database round-trip (e.g. PostgreSQL WITH RECURSIVE CTE)
     * or zero-copy in-memory pass. Returns {@link Optional#empty()} to fall back to step-by-step spreading.
     */
    default Optional<List<ScoredEventId>> spreadAndScoreBySeeds(SpreadQuery query) throws IOException {
        return Optional.empty();
    }

    void upsertIncremental(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException;

    /**
     * Atomically claims indexing ownership for an active (non-deleted) event and applies
     * incremental units, synapses, and postings inside a single transaction.
     * Returns true if this caller won the claim; false if already indexed or soft-deleted.
     */
    default boolean upsertIncrementalForEvent(
            String eventId,
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException {
        if (eventId == null || eventId.isBlank() || hasEngram(eventId)) {
            return false;
        }
        upsertIncremental(units, synapses, postings);
        return true;
    }

    void deletePostingsForEvent(String eventId) throws IOException;

    void replaceAll(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException;

    void touchActivatedUnits(Collection<String> unitIds, Instant activatedAt) throws IOException;

    /**
     * Batched plasticity update applying aggregated activation counts per unit (used by async lock-free recall flushing).
     */
    default void touchActivatedUnitCounts(Map<String, Long> unitDeltas, Instant activatedAt) throws IOException {
        if (unitDeltas == null || unitDeltas.isEmpty()) {
            return;
        }
        touchActivatedUnits(unitDeltas.keySet(), activatedAt);
    }

    // --- LSM-style background consolidation & compaction hooks ---

    CompactionState loadCompactionState() throws IOException;

    void saveCompactionState(CompactionState state) throws IOException;

    List<MemoryUnit> loadAllUnits() throws IOException;

    List<Synapse> loadAllSynapses() throws IOException;

    Map<String, List<EngramPosting>> findPostingsByEventIds(Collection<String> eventIds) throws IOException;

    default boolean hasEngram(String eventId) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return false;
        }
        return !findPostingsByEventIds(List.of(eventId)).isEmpty();
    }

    /**
     * Returns active event IDs that have an indexing claim marker but are missing actual postings
     * (e.g. due to partial derived-index corruption), so consolidation can repair them without double-counting.
     */
    default List<String> findClaimedEventsMissingPostings(int limit) throws IOException {
        return List.of();
    }

    int pruneDeletedEventPostings(Set<String> activeEventIds) throws IOException;

    /**
     * Returns true when this repository supports zero-heap set-based Major Compaction inside the database
     * (e.g., PostgreSQL), so scheduled Major cycles avoid loading millions of events into JVM heap.
     */
    default boolean supportsInPlaceMajorCompaction() {
        return false;
    }

    /**
     * Returns IDs of super-Hub units (SCHEMA or doc_freq >= 20 and doc_freq/totalDocs > 0.12) without
     * loading the full unit dictionary into JVM heap when backed by SQL.
     */
    default Set<String> findHubUnitIds(long totalDocs) throws IOException {
        Set<String> hubs = new LinkedHashSet<>();
        for (MemoryUnit unit : loadAllUnits()) {
            if (AssociativeScoring.isHub(unit, totalDocs)) {
                hubs.add(unit.id());
            }
        }
        return hubs;
    }

    /**
     * Optional set-based in-database global synapse weight recalibration (avoids loading millions
     * of synapses into JVM heap during 10M-scale Major Compaction). Returns empty to fall back to
     * in-memory recalibration via {@link #loadAllSynapses()}.
     */
    default Optional<Integer> recalibrateWeightsInPlace(
            long totalDocs,
            Set<String> hubUnitIds,
            double minPruneWeight
    ) throws IOException {
        return Optional.empty();
    }

    int pruneHubAndWeakSynapses(Set<String> hubUnitIds, double minWeight, int maxOutgoingPerUnit) throws IOException;

    boolean compactStorage() throws IOException;
}
