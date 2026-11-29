package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.infrastructure.persistence.MemoryRepository;

import java.io.IOException;
import java.util.List;

public final class InMemoryTemporalRetriever implements CandidateRetriever {
    private final MemoryRepository repository;

    public InMemoryTemporalRetriever(MemoryRepository repository) {
        this.repository = repository;
    }

    @Override
    public String name() {
        return "in-memory-temporal";
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.TEMPORAL;
    }

    @Override
    public List<RetrievedCandidate> retrieve(RecallContext context) throws IOException {
        if (!context.request().hasTemporalFilter()) {
            return List.of();
        }
        return repository.load().stream()
                .filter(event -> !event.deleted())
                .filter(event -> context.request().occurredFrom() == null
                        || !event.occurredTime().end().isBefore(context.request().occurredFrom()))
                .filter(event -> context.request().occurredTo() == null
                        || !event.occurredTime().start().isAfter(context.request().occurredTo()))
                .limit(context.candidateLimit())
                .map(RetrievedCandidate::of)
                .toList();
    }
}
