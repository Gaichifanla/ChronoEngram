package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.CompactionState;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.Synapse;

import java.io.IOException;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Database-native storage SPI for the sparse associative memory index.
 * Supports O(1) incremental writes, top-M directed synapse traversal, inverted Unit -> Event posting aggregation,
 * and LSM-style background consolidation / compaction operations.
 */
public interface AssociativeMemoryRepository {

    record EngramPosting(String unitId, String eventId, double strength, double engramNorm) {
    }

    record ScoredEventId(String eventId, double score, List<String> matchedUnitIds) {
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

    void upsertIncremental(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException;

    void deletePostingsForEvent(String eventId) throws IOException;

    void replaceAll(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException;

    void touchActivatedUnits(Collection<String> unitIds, Instant activatedAt) throws IOException;

    // --- LSM-style background consolidation & compaction hooks ---

    CompactionState loadCompactionState() throws IOException;

    void saveCompactionState(CompactionState state) throws IOException;

    List<MemoryUnit> loadAllUnits() throws IOException;

    List<Synapse> loadAllSynapses() throws IOException;

    Map<String, List<EngramPosting>> findPostingsByEventIds(Collection<String> eventIds) throws IOException;

    int pruneDeletedEventPostings(Set<String> activeEventIds) throws IOException;

    int pruneHubAndWeakSynapses(Set<String> hubUnitIds, double minWeight, int maxOutgoingPerUnit) throws IOException;

    boolean compactStorage() throws IOException;
}
