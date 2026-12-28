package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine.AssociativeCandidate;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine.RecallMode;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Primary sparse associative retriever backed by database-native inverted postings and directed spreading.
 * Runs FAST mode (2 hops) first and automatically escalates to DEEP mode (3 hops) when candidate count is thin.
 */
public final class AssociativeRetriever implements CandidateRetriever {
    private final AssociativeMemoryEngine associativeEngine;
    private final MemoryRepository memoryRepository;

    public AssociativeRetriever(AssociativeMemoryEngine associativeEngine, MemoryRepository memoryRepository) {
        this.associativeEngine = associativeEngine;
        this.memoryRepository = memoryRepository;
    }

    @Override
    public String name() {
        return "sparse-associative";
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.ASSOCIATIVE;
    }

    @Override
    public List<RetrievedCandidate> retrieve(RecallContext context) throws IOException {
        String cue = context.request().cue();
        if (cue.isBlank()) {
            return List.of();
        }
        int limit = context.candidateLimit();
        List<AssociativeCandidate> fastHits = associativeEngine.recallCandidates(cue, limit, RecallMode.FAST);
        Map<String, AssociativeCandidate> merged = new LinkedHashMap<>();
        for (AssociativeCandidate hit : fastHits) {
            merged.put(hit.eventId(), hit);
        }

        // Escalate to DEEP 3-hop exploration when fast mode finds fewer than topK candidates
        if (merged.size() < context.request().topK()) {
            List<AssociativeCandidate> deepHits = associativeEngine.recallCandidates(cue, limit, RecallMode.DEEP);
            for (AssociativeCandidate hit : deepHits) {
                merged.putIfAbsent(hit.eventId(), hit);
            }
        }

        if (merged.isEmpty()) {
            return List.of();
        }

        Map<String, MemoryEvent> eventsById = memoryRepository.findByIds(merged.keySet());
        List<RetrievedCandidate> candidates = new ArrayList<>(merged.size());
        for (AssociativeCandidate hit : merged.values()) {
            MemoryEvent event = eventsById.get(hit.eventId());
            if (event == null || event.deleted()) {
                continue;
            }
            candidates.add(new RetrievedCandidate(event, hit.score(), hit.reason(), hit.path()));
        }
        return candidates;
    }
}
