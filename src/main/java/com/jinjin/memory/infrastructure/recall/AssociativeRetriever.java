package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.RecallMode;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine.AssociativeCandidate;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Primary sparse associative retriever backed by database-native inverted postings and directed spreading.
 * Respects caller-specified RecallMode (AUTO / FAST / DEEP), relationKinds perspectives, and multi-entity cues.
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
        RecallRequest request = context.request();
        if (!request.hasCueOrEntities()) {
            return List.of();
        }
        String cue = request.cue();
        List<String> entityCues = request.entityCues();
        Set<String> relationKinds = request.relationKinds();
        int limit = context.candidateLimit();
        RecallMode mode = request.mode();

        Map<String, AssociativeCandidate> merged = new LinkedHashMap<>();
        if (mode == RecallMode.DEEP) {
            for (AssociativeCandidate hit : associativeEngine.recallCandidates(
                    cue, entityCues, limit, AssociativeMemoryEngine.RecallMode.DEEP, relationKinds)) {
                merged.put(hit.eventId(), hit);
            }
        } else {
            for (AssociativeCandidate hit : associativeEngine.recallCandidates(
                    cue, entityCues, limit, AssociativeMemoryEngine.RecallMode.FAST, relationKinds)) {
                merged.put(hit.eventId(), hit);
            }
            // Only escalate to DEEP 3-hop exploration when mode is AUTO and fast results are thin
            if (mode == RecallMode.AUTO && merged.size() < request.topK()) {
                for (AssociativeCandidate hit : associativeEngine.recallCandidates(
                        cue, entityCues, limit, AssociativeMemoryEngine.RecallMode.DEEP, relationKinds)) {
                    merged.putIfAbsent(hit.eventId(), hit);
                }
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
