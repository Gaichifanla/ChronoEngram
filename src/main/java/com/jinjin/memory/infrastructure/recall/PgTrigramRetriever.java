package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryRepository;
import com.jinjin.memory.infrastructure.search.QueryTerms;
import com.jinjin.memory.infrastructure.search.RecallQueryNormalizer;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class PgTrigramRetriever implements CandidateRetriever {
    private final PostgresMemoryRepository repository;

    public PgTrigramRetriever(PostgresMemoryRepository repository) {
        this.repository = repository;
    }

    @Override
    public String name() {
        return "pg-trigram";
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.LEXICAL;
    }

    @Override
    public List<RetrievedCandidate> retrieve(RecallContext context) throws IOException {
        String cue = context.request().effectiveCue();
        if (cue.isBlank()) {
            return List.of();
        }
        Map<String, MemoryEvent> dedup = new LinkedHashMap<>();
        for (MemoryEvent event : repository.searchByTrigram(cue, context.candidateLimit())) {
            dedup.putIfAbsent(event.id(), event);
        }
        String normalized = RecallQueryNormalizer.normalize(cue);
        if (!normalized.isBlank() && !normalized.equals(cue)) {
            for (MemoryEvent event : repository.searchByTrigram(normalized, context.candidateLimit())) {
                dedup.putIfAbsent(event.id(), event);
            }
        }
        if (dedup.size() < context.request().topK()) {
            for (String term : QueryTerms.from(cue).terms()) {
                if (term.length() < 2) {
                    continue;
                }
                for (MemoryEvent event : repository.searchByTrigram(term, context.candidateLimit())) {
                    dedup.putIfAbsent(event.id(), event);
                }
                if (dedup.size() >= context.candidateLimit()) {
                    break;
                }
            }
        }
        return dedup.values().stream().map(RetrievedCandidate::of).toList();
    }
}
