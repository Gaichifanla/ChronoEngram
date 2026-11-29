package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryRepository;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

public final class PgTemporalRetriever implements CandidateRetriever {
    private final PostgresMemoryRepository repository;

    public PgTemporalRetriever(PostgresMemoryRepository repository) {
        this.repository = repository;
    }

    @Override
    public String name() {
        return "pg-tstzrange";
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
        Instant from = context.request().occurredFrom() != null ? context.request().occurredFrom() : Instant.EPOCH;
        Instant to = context.request().occurredTo() != null
                ? context.request().occurredTo()
                : Instant.now().plusSeconds(365L * 86400 * 100);
        return repository.findByOccurredRange(from, to, context.candidateLimit())
                .stream()
                .map(RetrievedCandidate::of)
                .toList();
    }
}
