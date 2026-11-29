package com.jinjin.memory.domain;

import java.time.Instant;

/**
 * Unified recall request for selecting top-K memories under a token budget.
 */
public record RecallRequest(
        String cue,
        int topK,
        int maxTokens,
        Instant occurredFrom,
        Instant occurredTo,
        String sourceFilter,
        double minConfidence
) {
    public static final int DEFAULT_TOP_K = 5;
    public static final int DEFAULT_MAX_TOKENS = 1500;

    public RecallRequest {
        cue = cue == null ? "" : cue.trim();
        topK = topK <= 0 ? DEFAULT_TOP_K : topK;
        maxTokens = maxTokens <= 0 ? DEFAULT_MAX_TOKENS : maxTokens;
        sourceFilter = sourceFilter == null ? "" : sourceFilter.trim();
        minConfidence = Math.max(0.0, Math.min(1.0, minConfidence));
    }

    public static RecallRequest of(String cue) {
        return new RecallRequest(cue, DEFAULT_TOP_K, DEFAULT_MAX_TOKENS, null, null, "", 0.0);
    }

    public static RecallRequest of(String cue, int topK, int maxTokens) {
        return new RecallRequest(cue, topK, maxTokens, null, null, "", 0.0);
    }

    public boolean hasTemporalFilter() {
        return occurredFrom != null || occurredTo != null;
    }
}
