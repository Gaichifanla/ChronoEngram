package com.jinjin.memory.infrastructure.search;

import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SelectedMemory;
import com.jinjin.memory.infrastructure.util.TextNormalizer;
import com.jinjin.memory.infrastructure.util.TokenEstimator;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Fuses multi-channel candidates (lexical, vector, temporal) via RRF,
 * applies abstention filtering, promotes/attaches timeline corrections,
 * deduplicates, and packs within K and maxTokens budgets.
 */
public class ContextPackSelector {
    private static final double RRF_K = 60.0;
    private static final double WEIGHT_LEXICAL = 1.0;
    private static final double WEIGHT_VECTOR = 1.25;
    private static final double WEIGHT_TEMPORAL = 0.6;
    private static final double MIN_VECTOR_SIMILARITY = 0.42;
    private static final double STRONG_VECTOR_EVIDENCE = 0.55;
    private static final double CORRECTION_PROMOTION_BOOST = 0.018;
    private static final double SUPERSEDED_PENALTY = 0.72;

    public record VectorCandidate(MemoryEvent event, double similarity) {
    }

    public ContextPack select(
            RecallRequest request,
            List<MemoryEvent> lexicalRanked,
            List<VectorCandidate> vectorRanked,
            List<MemoryEvent> temporalRanked,
            Map<String, List<MemoryEvent>> topicTimelines
    ) {
        if (request == null || (request.cue().isBlank() && !request.hasTemporalFilter())) {
            return ContextPack.empty(request == null ? "" : request.cue(),
                    request == null ? RecallRequest.DEFAULT_MAX_TOKENS : request.maxTokens());
        }

        SearchQueryProfile profile = SearchQueryProfile.of(request.cue());
        Map<String, CandidateAccumulator> pool = new LinkedHashMap<>();

        // 1. Lexical channel (pg_trgm or keyword)
        int rank = 1;
        for (MemoryEvent event : safeList(lexicalRanked)) {
            if (!passesHardFilters(event, request)) {
                continue;
            }
            CandidateAccumulator acc = pool.computeIfAbsent(event.id(), ignored -> new CandidateAccumulator(event));
            acc.rrfScore += WEIGHT_LEXICAL / (RRF_K + rank);
            acc.channels.add("关键词/模糊召回#" + rank);
            rank++;
        }

        // 2. Vector channel (pgvector HNSW or local embedding)
        rank = 1;
        for (VectorCandidate candidate : safeList(vectorRanked)) {
            MemoryEvent event = candidate.event();
            if (!passesHardFilters(event, request) || candidate.similarity() < MIN_VECTOR_SIMILARITY) {
                continue;
            }
            CandidateAccumulator acc = pool.computeIfAbsent(event.id(), ignored -> new CandidateAccumulator(event));
            acc.rrfScore += WEIGHT_VECTOR / (RRF_K + rank);
            acc.vectorSimilarity = Math.max(acc.vectorSimilarity, candidate.similarity());
            acc.channels.add(String.format("向量召回#%d(%.2f)", rank, candidate.similarity()));
            rank++;
        }

        // 3. Temporal channel (tstzrange)
        rank = 1;
        for (MemoryEvent event : safeList(temporalRanked)) {
            if (!passesHardFilters(event, request)) {
                continue;
            }
            CandidateAccumulator acc = pool.computeIfAbsent(event.id(), ignored -> new CandidateAccumulator(event));
            acc.rrfScore += WEIGHT_TEMPORAL / (RRF_K + rank);
            acc.temporalMatched = true;
            acc.channels.add("时间区间命中#" + rank);
            rank++;
        }

        if (pool.isEmpty()) {
            return ContextPack.empty(request.cue(), request.maxTokens());
        }

        // 4. Lexical profile scoring + abstention gate
        Map<String, CandidateAccumulator> evidenced = new LinkedHashMap<>();
        for (CandidateAccumulator acc : pool.values()) {
            List<String> lexicalReasons = new ArrayList<>();
            double lexicalScore = request.cue().isBlank() ? 0.0 : profile.lexicalScore(acc.event, lexicalReasons);
            boolean hasEvidence = request.cue().isBlank()
                    ? acc.temporalMatched
                    : (profile.hasSufficientEvidence(acc.event) || acc.vectorSimilarity >= STRONG_VECTOR_EVIDENCE);
            if (!hasEvidence) {
                continue;
            }
            acc.finalScore = acc.rrfScore
                    + (lexicalScore / 2500.0)
                    + (acc.event.confidence() * 0.002);
            acc.reasons.addAll(acc.channels);
            acc.reasons.addAll(lexicalReasons);
            evidenced.put(acc.event.id(), acc);
        }

        if (evidenced.isEmpty()) {
            return ContextPack.empty(request.cue(), request.maxTokens());
        }

        // 5. Correction-aware timeline enrichment
        applyTimelineCorrections(evidenced, topicTimelines, request);

        // 6. Rank, deduplicate, and pack under topK + maxTokens budget
        List<CandidateAccumulator> ordered = evidenced.values().stream()
                .sorted(Comparator.comparingDouble((CandidateAccumulator acc) -> acc.finalScore).reversed()
                        .thenComparing(acc -> acc.event.learnedAt(), Comparator.reverseOrder()))
                .toList();

        List<SelectedMemory> selected = new ArrayList<>();
        Set<String> seenContent = new HashSet<>();
        int totalTokens = 0;
        boolean truncated = false;

        for (CandidateAccumulator acc : ordered) {
            String contentKey = TextNormalizer.normalize(acc.event.content());
            if (!contentKey.isBlank() && !seenContent.add(contentKey)) {
                continue;
            }

            if (selected.size() >= request.topK()) {
                truncated = true;
                break;
            }

            int entryTokens = TokenEstimator.estimateMemoryEntryTokens(
                    acc.event.content(), acc.latestCorrectionContent
            );
            if (!selected.isEmpty() && totalTokens + entryTokens > request.maxTokens()) {
                truncated = true;
                continue;
            }

            selected.add(new SelectedMemory(
                    acc.event.id(),
                    acc.event.topicKey(),
                    acc.event.eventType(),
                    acc.event.content(),
                    acc.event.occurredTime(),
                    acc.event.learnedAt(),
                    acc.event.source(),
                    roundScore(acc.finalScore * 1000.0),
                    acc.event.confidence(),
                    String.join("；", acc.reasons.stream().distinct().limit(6).toList()),
                    buildRecallPath(acc.event),
                    acc.supersededByEventId,
                    acc.latestCorrectionContent,
                    entryTokens
            ));
            totalTokens += entryTokens;
            if (totalTokens > request.maxTokens()) {
                truncated = true;
                break;
            }
        }

        if (selected.isEmpty()) {
            return ContextPack.empty(request.cue(), request.maxTokens());
        }
        return new ContextPack(request.cue(), List.copyOf(selected), totalTokens, request.maxTokens(), truncated, false);
    }

    private void applyTimelineCorrections(
            Map<String, CandidateAccumulator> evidenced,
            Map<String, List<MemoryEvent>> topicTimelines,
            RecallRequest request
    ) {
        if (topicTimelines == null || topicTimelines.isEmpty()) {
            return;
        }
        Map<String, MemoryEvent> latestRevisionByTopic = new HashMap<>();
        for (Map.Entry<String, List<MemoryEvent>> entry : topicTimelines.entrySet()) {
            String topic = entry.getKey();
            if (topic == null || topic.isBlank() || entry.getValue() == null) {
                continue;
            }
            entry.getValue().stream()
                    .filter(event -> !event.deleted())
                    .filter(event -> event.eventType() == EventType.CORRECTION || event.eventType() == EventType.UPDATE)
                    .max(Comparator.comparing(MemoryEvent::learnedAt))
                    .ifPresent(latest -> latestRevisionByTopic.put(topic, latest));
        }

        List<CandidateAccumulator> snapshot = new ArrayList<>(evidenced.values());
        for (CandidateAccumulator acc : snapshot) {
            String topic = acc.event.topicKey();
            if (topic == null || topic.isBlank()) {
                continue;
            }
            MemoryEvent latest = latestRevisionByTopic.get(topic);
            if (latest == null) {
                continue;
            }
            if (latest.id().equals(acc.event.id())) {
                acc.finalScore += CORRECTION_PROMOTION_BOOST;
                acc.reasons.add("时间轴最新更正置顶");
                continue;
            }
            if (latest.learnedAt().isAfter(acc.event.learnedAt())) {
                double baseScoreBeforePenalty = acc.finalScore;
                acc.supersededByEventId = latest.id();
                acc.latestCorrectionContent = latest.content();
                acc.finalScore *= SUPERSEDED_PENALTY;
                acc.reasons.add("已被后续更正(" + latest.id() + ")");

                if (passesHardFilters(latest, request)) {
                    CandidateAccumulator revisionAcc = evidenced.computeIfAbsent(
                            latest.id(),
                            ignored -> new CandidateAccumulator(latest)
                    );
                    double promotedScore = Math.max(revisionAcc.finalScore, baseScoreBeforePenalty)
                            + CORRECTION_PROMOTION_BOOST;
                    revisionAcc.finalScore = promotedScore;
                    revisionAcc.reasons.add("时间轴最新更正置顶");
                }
            }
        }
    }

    private boolean passesHardFilters(MemoryEvent event, RecallRequest request) {
        if (event == null || event.deleted()) {
            return false;
        }
        if (event.confidence() < request.minConfidence()) {
            return false;
        }
        if (!request.sourceFilter().isBlank() && !request.sourceFilter().equalsIgnoreCase(event.source())) {
            return false;
        }
        if (request.occurredFrom() != null && event.occurredTime().end().isBefore(request.occurredFrom())) {
            return false;
        }
        if (request.occurredTo() != null && event.occurredTime().start().isAfter(request.occurredTo())) {
            return false;
        }
        return true;
    }

    private static List<String> buildRecallPath(MemoryEvent event) {
        LinkedHashSet<String> path = new LinkedHashSet<>();
        if (event.schemaLabel() != null && !event.schemaLabel().isBlank()) {
            path.add(event.schemaLabel());
        }
        if (event.themeLabel() != null && !event.themeLabel().isBlank()) {
            path.add(event.themeLabel());
        }
        if (event.conceptLabel() != null && !event.conceptLabel().isBlank()) {
            path.add(event.conceptLabel());
        }
        if (event.topicKey() != null && !event.topicKey().isBlank()) {
            path.add(event.topicKey());
        }
        return List.copyOf(path);
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static double roundScore(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static final class CandidateAccumulator {
        private final MemoryEvent event;
        private double rrfScore;
        private double finalScore;
        private double vectorSimilarity;
        private boolean temporalMatched;
        private final List<String> channels = new ArrayList<>();
        private final List<String> reasons = new ArrayList<>();
        private String supersededByEventId = "";
        private String latestCorrectionContent = "";

        private CandidateAccumulator(MemoryEvent event) {
            this.event = event;
        }
    }
}
