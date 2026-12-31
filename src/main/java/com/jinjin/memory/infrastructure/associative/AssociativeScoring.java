package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.Synapse;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Single source of truth for sparse associative graph scoring, Hub detection, unit-type conductivity,
 * and fan-out capping shared across foreground indexing, background consolidation, and bulk loading.
 */
public final class AssociativeScoring {
    public static final long HUB_MIN_CORPUS_DOCS = 30L;
    public static final long HUB_MIN_DOC_FREQ = 20L;
    public static final double HUB_MAX_CORPUS_RATIO = 0.12;
    public static final int DEFAULT_MAX_OUTGOING_PER_UNIT = 64;
    public static final double DEFAULT_MIN_SYNAPSE_WEIGHT = 0.025;

    /**
     * Type-safe directed unit-pair key replacing ad-hoc {@code fromId + "->" + toId} string keys.
     */
    public record DirectedEdge(String fromUnitId, String toUnitId) {
        public static DirectedEdge of(Synapse synapse) {
            return new DirectedEdge(synapse.fromUnitId(), synapse.toUnitId());
        }
    }

    private AssociativeScoring() {
    }

    /**
     * Directed conditional-probability * IDF weight:
     * w(A -> B) = (coCount / (docFreq(A) + 0.8)) * (0.25 + 0.75 * normalizedIdf(B))
     */
    public static double directedWeight(long coCount, long fromDocFreq, long toDocFreq, long totalDocs) {
        double condProb = (double) coCount / (Math.max(1L, fromDocFreq) + 0.8);
        double idfB = idfRarity(toDocFreq, totalDocs);
        double raw = condProb * (0.25 + 0.75 * idfB);
        return clampWeight(raw);
    }

    public static double clampWeight(double raw) {
        return Math.max(0.02, Math.min(0.99, raw));
    }

    /**
     * Smooth IDF-like specificity in [0.15, 1.0], suppressing high-frequency terms without deleting them.
     */
    public static double idfRarity(long docFreq, long totalDocs) {
        long n = Math.max(2L, totalDocs);
        long df = Math.max(1L, Math.min(docFreq, n));
        double idf = Math.log1p((double) (n + 1) / (df + 1)) / Math.log1p((double) (n + 2) / 2.0);
        return Math.max(0.15, Math.min(1.0, idf));
    }

    public static boolean isHub(MemoryUnit unit, long totalDocs) {
        return unit == null || isHub(unit.type(), unit.occurrenceCount(), totalDocs);
    }

    public static boolean isHub(MemoryUnitType type, long docFreq, long totalDocs) {
        if (type == null || type == MemoryUnitType.SCHEMA) {
            return true;
        }
        return totalDocs >= HUB_MIN_CORPUS_DOCS
                && docFreq >= HUB_MIN_DOC_FREQ
                && ((double) docFreq / totalDocs) > HUB_MAX_CORPUS_RATIO;
    }

    public static double typeConductivity(MemoryUnitType type) {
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

    public static MemoryUnitType preferredType(MemoryUnitType existing, MemoryUnitType incoming) {
        return typeOrder(incoming) < typeOrder(existing) ? incoming : existing;
    }

    public static int typeOrder(MemoryUnitType type) {
        if (type == null) {
            return 4;
        }
        return switch (type) {
            case ENTITY -> 0;
            case CONCEPT -> 1;
            case FEATURE -> 2;
            case THEME -> 3;
            case SCHEMA -> 4;
        };
    }

    public static double stabilityForDocFreq(long docFreq) {
        return Math.min(0.99, 0.45 + Math.log1p(Math.max(0L, docFreq)) / 12.0);
    }

    /**
     * Retains at most {@code maxOutgoingPerUnit} strongest synapses per (fromUnitId, relationKind).
     */
    public static List<Synapse> capOutgoingSynapses(List<Synapse> synapses, int maxOutgoingPerUnit) {
        if (synapses == null || synapses.isEmpty() || maxOutgoingPerUnit <= 0) {
            return synapses == null ? List.of() : List.copyOf(synapses);
        }
        Map<String, List<Synapse>> grouped = new HashMap<>();
        for (Synapse synapse : synapses) {
            grouped.computeIfAbsent(synapse.fromUnitId() + "|" + synapse.relationKind(), ignored -> new ArrayList<>())
                    .add(synapse);
        }
        List<Synapse> kept = new ArrayList<>(Math.min(synapses.size(), grouped.size() * maxOutgoingPerUnit));
        Comparator<Synapse> byStrength = Comparator.comparingDouble(Synapse::weight).reversed()
                .thenComparing(Comparator.comparingLong(Synapse::coActivationCount).reversed());
        for (List<Synapse> edges : grouped.values()) {
            if (edges.size() > maxOutgoingPerUnit) {
                edges.sort(byStrength);
                kept.addAll(edges.subList(0, maxOutgoingPerUnit));
            } else {
                kept.addAll(edges);
            }
        }
        return kept;
    }
}
