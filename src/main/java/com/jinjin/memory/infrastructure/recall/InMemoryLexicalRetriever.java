package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.SearchResult;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;
import com.jinjin.memory.infrastructure.search.SearchEngine;

import java.io.IOException;
import java.util.List;

public final class InMemoryLexicalRetriever implements CandidateRetriever {
    private final MemoryRepository repository;
    private final SearchEngine searchEngine;

    public InMemoryLexicalRetriever(MemoryRepository repository, SearchEngine searchEngine) {
        this.repository = repository;
        this.searchEngine = searchEngine;
    }

    @Override
    public String name() {
        return "in-memory-lexical";
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.LEXICAL;
    }

    @Override
    public List<RetrievedCandidate> retrieve(RecallContext context) throws IOException {
        if (context.request().cue().isBlank()) {
            return List.of();
        }
        List<MemoryEvent> active = repository.load().stream().filter(event -> !event.deleted()).toList();
        return searchEngine.search(
                        context.request().cue(),
                        active,
                        context.candidateLimit(),
                        context.understanding()
                ).stream()
                .map(SearchResult::record)
                .map(RetrievedCandidate::of)
                .toList();
    }
}
