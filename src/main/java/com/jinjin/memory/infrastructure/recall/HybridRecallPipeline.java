package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.infrastructure.search.ContextPackSelector;
import com.jinjin.memory.infrastructure.semantic.SemanticUnderstanding;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Storage-agnostic recall orchestrator:
 * fans out across pluggable {@link CandidateRetriever} channels (with Sparse Associative as primary channel),
 * loads topic timelines for correction awareness, and delegates fusion/packing to {@link ContextPackSelector}.
 */
public final class HybridRecallPipeline {
    private final List<CandidateRetriever> retrievers;
    private final TopicTimelineLoader timelineLoader;
    private final ContextPackSelector selector;

    public HybridRecallPipeline(
            List<CandidateRetriever> retrievers,
            TopicTimelineLoader timelineLoader,
            ContextPackSelector selector
    ) {
        this.retrievers = List.copyOf(retrievers);
        this.timelineLoader = timelineLoader;
        this.selector = selector;
    }

    public ContextPack execute(RecallRequest request, Optional<SemanticUnderstanding> understanding) throws IOException {
        if (request == null || (!request.hasCueOrEntities() && !request.hasTemporalFilter())) {
            return ContextPack.empty(request == null ? "" : request.effectiveCue(),
                    request == null ? RecallRequest.DEFAULT_MAX_TOKENS : request.maxTokens());
        }

        int candidateLimit = Math.max(request.topK() * 6, 30);
        RecallContext context = new RecallContext(request, candidateLimit, understanding);

        List<ContextPackSelector.AssociativeCandidate> associative = new ArrayList<>();
        Map<String, MemoryEvent> lexical = new LinkedHashMap<>();
        List<ContextPackSelector.VectorCandidate> vector = new ArrayList<>();
        Map<String, MemoryEvent> temporal = new LinkedHashMap<>();

        for (CandidateRetriever retriever : retrievers) {
            List<RetrievedCandidate> hits = retriever.retrieve(context);
            switch (retriever.channel()) {
                case ASSOCIATIVE -> hits.forEach(hit ->
                        associative.add(new ContextPackSelector.AssociativeCandidate(
                                hit.event(), hit.signalScore(), hit.reason(), hit.recallPath()
                        )));
                case LEXICAL -> hits.forEach(hit -> lexical.putIfAbsent(hit.event().id(), hit.event()));
                case VECTOR -> hits.forEach(hit ->
                        vector.add(new ContextPackSelector.VectorCandidate(hit.event(), hit.signalScore())));
                case TEMPORAL -> hits.forEach(hit -> temporal.putIfAbsent(hit.event().id(), hit.event()));
            }
        }

        Set<String> topics = new LinkedHashSet<>();
        associative.forEach(item -> addIfPresent(topics, item.event().topicKey()));
        lexical.values().forEach(event -> addIfPresent(topics, event.topicKey()));
        vector.forEach(item -> addIfPresent(topics, item.event().topicKey()));
        temporal.values().forEach(event -> addIfPresent(topics, event.topicKey()));

        Map<String, List<MemoryEvent>> timelines = topics.isEmpty()
                ? Map.of()
                : timelineLoader.loadTimelines(topics);

        return selector.select(
                request,
                associative,
                new ArrayList<>(lexical.values()),
                vector,
                new ArrayList<>(temporal.values()),
                timelines
        );
    }

    private static void addIfPresent(Set<String> set, String value) {
        if (value != null && !value.isBlank()) {
            set.add(value);
        }
    }
}
