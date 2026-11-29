package com.jinjin.memory.domain;

import java.util.List;

/**
 * Structured memory context package ready to be injected into an LLM context window.
 */
public record ContextPack(
        String cue,
        List<SelectedMemory> selectedMemories,
        int totalEstimatedTokens,
        int maxTokens,
        boolean truncated,
        boolean abstained
) {
    public static ContextPack empty(String cue, int maxTokens) {
        return new ContextPack(cue, List.of(), 0, maxTokens, false, true);
    }
}
