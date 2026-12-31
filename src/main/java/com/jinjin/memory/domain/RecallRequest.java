package com.jinjin.memory.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Unified recall request for selecting top-K memories under a token budget,
 * with generic associative spreading primitives (mode, relation perspectives, multi-entity cues)
 * and structured filters (tags, event types, temporal range, source, confidence).
 */
public record RecallRequest(
        String cue,
        int topK,
        int maxTokens,
        Instant occurredFrom,
        Instant occurredTo,
        String sourceFilter,
        double minConfidence,
        RecallMode mode,
        Set<String> relationKinds,
        List<String> entityCues,
        Set<String> requiredTags,
        Set<EventType> eventTypes
) {
    public static final int DEFAULT_TOP_K = 5;
    public static final int DEFAULT_MAX_TOKENS = 1500;
    public static final Set<String> VALID_RELATION_KINDS = Set.of(
            Synapse.RELATION_CO_OCCUR,
            Synapse.RELATION_TEMPORAL,
            Synapse.RELATION_CORRECTION
    );

    public RecallRequest {
        cue = cue == null ? "" : cue.trim();
        topK = topK <= 0 ? DEFAULT_TOP_K : topK;
        maxTokens = maxTokens <= 0 ? DEFAULT_MAX_TOKENS : maxTokens;
        sourceFilter = sourceFilter == null ? "" : sourceFilter.trim();
        minConfidence = Math.max(0.0, Math.min(1.0, minConfidence));
        mode = mode == null ? RecallMode.AUTO : mode;
        relationKinds = normalizeRelationKinds(relationKinds);
        entityCues = normalizeList(entityCues);
        requiredTags = normalizeSet(requiredTags);
        eventTypes = eventTypes == null ? Set.of() : Set.copyOf(eventTypes);
    }

    /** Backward-compatible 7-argument constructor. */
    public RecallRequest(
            String cue,
            int topK,
            int maxTokens,
            Instant occurredFrom,
            Instant occurredTo,
            String sourceFilter,
            double minConfidence
    ) {
        this(cue, topK, maxTokens, occurredFrom, occurredTo, sourceFilter, minConfidence,
                RecallMode.AUTO, Set.of(), List.of(), Set.of(), Set.of());
    }

    public static RecallRequest of(String cue) {
        return new RecallRequest(cue, DEFAULT_TOP_K, DEFAULT_MAX_TOKENS, null, null, "", 0.0);
    }

    public static RecallRequest of(String cue, int topK, int maxTokens) {
        return new RecallRequest(cue, topK, maxTokens, null, null, "", 0.0);
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean hasTemporalFilter() {
        return occurredFrom != null || occurredTo != null;
    }

    public boolean hasCueOrEntities() {
        return !cue.isBlank() || !entityCues.isEmpty();
    }

    /**
     * Returns the natural-language cue if present, otherwise joins explicit entity cues so downstream
     * lexical/profile stages seamlessly handle entity-only multi-cue queries.
     */
    public String effectiveCue() {
        if (!cue.isBlank()) {
            return cue;
        }
        return entityCues.isEmpty() ? "" : String.join(" ", entityCues);
    }

    private static Set<String> normalizeRelationKinds(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String upper = item.trim().toUpperCase(Locale.ROOT);
            if (!VALID_RELATION_KINDS.contains(upper)) {
                throw new IllegalArgumentException(
                        "Invalid relation kind '" + item + "'. Supported values: CO_OCCUR, TEMPORAL, CORRECTION"
                );
            }
            normalized.add(upper);
        }
        return Set.copyOf(normalized);
    }

    private static List<String> normalizeList(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> dedup = new LinkedHashSet<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                dedup.add(item.trim());
            }
        }
        return List.copyOf(dedup);
    }

    private static Set<String> normalizeSet(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                set.add(item.trim());
            }
        }
        return Set.copyOf(set);
    }

    public static final class Builder {
        private String cue = "";
        private int topK = DEFAULT_TOP_K;
        private int maxTokens = DEFAULT_MAX_TOKENS;
        private Instant occurredFrom;
        private Instant occurredTo;
        private String sourceFilter = "";
        private double minConfidence = 0.0;
        private RecallMode mode = RecallMode.AUTO;
        private Set<String> relationKinds = Set.of();
        private List<String> entityCues = List.of();
        private Set<String> requiredTags = Set.of();
        private Set<EventType> eventTypes = Set.of();

        public Builder cue(String cue) { this.cue = cue; return this; }
        public Builder topK(int topK) { this.topK = topK; return this; }
        public Builder maxTokens(int maxTokens) { this.maxTokens = maxTokens; return this; }
        public Builder occurredFrom(Instant occurredFrom) { this.occurredFrom = occurredFrom; return this; }
        public Builder occurredTo(Instant occurredTo) { this.occurredTo = occurredTo; return this; }
        public Builder sourceFilter(String sourceFilter) { this.sourceFilter = sourceFilter; return this; }
        public Builder minConfidence(double minConfidence) { this.minConfidence = minConfidence; return this; }
        public Builder mode(RecallMode mode) { this.mode = mode; return this; }
        public Builder relationKinds(Collection<String> relationKinds) {
            this.relationKinds = relationKinds == null ? Set.of() : new LinkedHashSet<>(relationKinds);
            return this;
        }
        public Builder entityCues(Collection<String> entityCues) {
            this.entityCues = entityCues == null ? List.of() : List.copyOf(entityCues);
            return this;
        }
        public Builder requiredTags(Collection<String> requiredTags) {
            this.requiredTags = requiredTags == null ? Set.of() : new LinkedHashSet<>(requiredTags);
            return this;
        }
        public Builder eventTypes(Collection<EventType> eventTypes) {
            this.eventTypes = eventTypes == null ? Set.of() : new LinkedHashSet<>(eventTypes);
            return this;
        }

        public RecallRequest build() {
            return new RecallRequest(
                    cue, topK, maxTokens, occurredFrom, occurredTo, sourceFilter, minConfidence,
                    mode, relationKinds, entityCues, requiredTags, eventTypes
            );
        }
    }
}
