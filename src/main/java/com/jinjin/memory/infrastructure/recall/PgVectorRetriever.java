package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryRepository;

import java.io.IOException;
import java.util.List;

public final class PgVectorRetriever implements CandidateRetriever {
    private final PostgresMemoryRepository repository;

    public PgVectorRetriever(PostgresMemoryRepository repository) {
        this.repository = repository;
    }

    @Override
    public String name() {
        return "pgvector-hnsw";
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.VECTOR;
    }

    @Override
    public List<RetrievedCandidate> retrieve(RecallContext context) throws IOException {
        if (context.understanding().isEmpty() || context.understanding().get().queryEmbedding().isEmpty()) {
            return List.of();
        }
        return repository.searchByVector(context.understanding().get().queryEmbedding(), context.candidateLimit())
                .stream()
                .map(scored -> new RetrievedCandidate(scored.event(), scored.similarity()))
                .toList();
    }
}
