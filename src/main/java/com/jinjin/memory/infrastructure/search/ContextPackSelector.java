package com.jinjin.memory.infrastructure.search;

import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SelectedMemory;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.util.TextNormalizer;
import com.jinjin.memory.infrastructure.util.TokenEstimator;

import java.time.LocalDate;
import java.time.ZoneId;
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
 * Fuses multi-channel candidates via weighted RRF with Sparse Associative Recall as the dominant primary channel
 * and cosine vector demoted to a low-weight secondary signal.
 * Applies abstention filtering, promotes/attaches timeline corrections, deduplicates, and packs within K and maxTokens budgets.
 */
public class ContextPackSelector {
    private static final double RRF_K = 60.0;
    private static final double WEIGHT_ASSOCIATIVE = 1.45;
    private static final double WEIGHT_LEXICAL = 1.0;
    private static final double WEIGHT_TEMPORAL = 0.6;
    private static final double WEIGHT_VECTOR = 0.45;

    private static final double MIN_ASSOCIATIVE_SCORE = 0.03;
    private static final double STRONG_ASSOCIATIVE_EVIDENCE = 0.06;
    private static final double MIN_VECTOR_SIMILARITY = 0.50;
    private static final double STRONG_VECTOR_EVIDENCE = 0.78;
    private static final double CORRECTION_PROMOTION_BOOST = 0.004;
    private static final double SUPERSEDED_PENALTY = 0.72;

    public record VectorCandidate(MemoryEvent event, double similarity) {
    }

    public record AssociativeCandidate(
            MemoryEvent event,
            double score,
            String reason,
            List<String> recallPath
    ) {
        public AssociativeCandidate {
            reason = reason == null ? "" : reason;
            recallPath = recallPath == null ? List.of() : List.copyOf(recallPath);
        }
    }

    public ContextPack select(
            RecallRequest request,
            List<MemoryEvent> lexicalRanked,
            List<VectorCandidate> vectorRanked,
            List<MemoryEvent> temporalRanked,
            Map<String, List<MemoryEvent>> topicTimelines
    ) {
        return select(request, List.of(), lexicalRanked, vectorRanked, temporalRanked, topicTimelines);
    }

    public ContextPack select(
            RecallRequest request,
            List<AssociativeCandidate> associativeRanked,
            List<MemoryEvent> lexicalRanked,
            List<VectorCandidate> vectorRanked,
            List<MemoryEvent> temporalRanked,
            Map<String, List<MemoryEvent>> topicTimelines
    ) {
        if (request == null || (!request.hasCueOrEntities() && !request.hasTemporalFilter())) {
            return ContextPack.empty(request == null ? "" : request.effectiveCue(),
                    request == null ? RecallRequest.DEFAULT_MAX_TOKENS : request.maxTokens());
        }

        String effectiveCue = request.effectiveCue();
        SearchQueryProfile profile = SearchQueryProfile.of(effectiveCue);
        Map<String, CandidateAccumulator> pool = new LinkedHashMap<>();

        // 1. Primary dominant channel: Sparse Associative Spreading Recall
        int rank = 1;
        for (AssociativeCandidate candidate : safeList(associativeRanked)) {
            MemoryEvent event = candidate.event();
            if (!passesHardFilters(event, request) || candidate.score() < MIN_ASSOCIATIVE_SCORE) {
                continue;
            }
            CandidateAccumulator acc = pool.computeIfAbsent(event.id(), ignored -> new CandidateAccumulator(event));
            acc.rrfScore += WEIGHT_ASSOCIATIVE / (RRF_K + rank);
            acc.associativeScore = Math.max(acc.associativeScore, candidate.score());
            if (!candidate.recallPath().isEmpty() && acc.associativePath.isEmpty()) {
                acc.associativePath.addAll(candidate.recallPath());
            }
            if (!candidate.reason().isBlank()) {
                acc.channels.add(candidate.reason());
            } else {
                acc.channels.add(String.format("稀疏联想#%d(%.2f)", rank, candidate.score()));
            }
            rank++;
        }

        // 2. Lexical anchor channel (pg_trgm or keyword)
        rank = 1;
        for (MemoryEvent event : safeList(lexicalRanked)) {
            if (!passesHardFilters(event, request)) {
                continue;
            }
            CandidateAccumulator acc = pool.computeIfAbsent(event.id(), ignored -> new CandidateAccumulator(event));
            acc.rrfScore += WEIGHT_LEXICAL / (RRF_K + rank);
            acc.channels.add("关键词/模糊召回#" + rank);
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

        // 4. Demoted optional vector channel (strictly secondary to sparse associative + lexical)
        rank = 1;
        for (VectorCandidate candidate : safeList(vectorRanked)) {
            MemoryEvent event = candidate.event();
            if (!passesHardFilters(event, request) || candidate.similarity() < MIN_VECTOR_SIMILARITY) {
                continue;
            }
            CandidateAccumulator acc = pool.computeIfAbsent(event.id(), ignored -> new CandidateAccumulator(event));
            acc.rrfScore += WEIGHT_VECTOR / (RRF_K + rank);
            acc.vectorSimilarity = Math.max(acc.vectorSimilarity, candidate.similarity());
            acc.channels.add(String.format("向量辅助#%d(%.2f)", rank, candidate.similarity()));
            rank++;
        }

        if (pool.isEmpty()) {
            return ContextPack.empty(effectiveCue, request.maxTokens());
        }

        // 5. Lexical profile scoring + abstention gate (associative spreading enables verified multi-hop recall)
        Map<String, CandidateAccumulator> evidenced = new LinkedHashMap<>();
        for (CandidateAccumulator acc : pool.values()) {
            List<String> lexicalReasons = new ArrayList<>();
            double lexicalScore = effectiveCue.isBlank() ? 0.0 : profile.lexicalScore(acc.event, lexicalReasons);
            boolean hasEvidence = effectiveCue.isBlank()
                    ? acc.temporalMatched
                    : (acc.associativeScore >= STRONG_ASSOCIATIVE_EVIDENCE
                    || profile.hasSufficientEvidence(acc.event)
                    || acc.vectorSimilarity >= STRONG_VECTOR_EVIDENCE);
            if (!hasEvidence) {
                continue;
            }
            acc.finalScore = acc.rrfScore
                    + (Math.min(acc.associativeScore, 2.0) * 0.008)
                    + (lexicalScore / 2500.0)
                    + (acc.event.confidence() * 0.002);
            acc.reasons.addAll(acc.channels);
            acc.reasons.addAll(lexicalReasons);
            evidenced.put(acc.event.id(), acc);
        }

        if (evidenced.isEmpty()) {
            return ContextPack.empty(effectiveCue, request.maxTokens());
        }

        // 6. Correction-aware timeline enrichment
        applyTimelineCorrections(evidenced, topicTimelines, request);

        // 7. Rank, deduplicate, and pack under topK + maxTokens budget
        List<CandidateAccumulator> ordered = evidenced.values().stream()
                .sorted(Comparator.comparingDouble((CandidateAccumulator acc) -> acc.finalScore).reversed()
                        .thenComparing(acc -> acc.event.learnedAt(), Comparator.reverseOrder()))
                .toList();

        List<SelectedMemory> selected = new ArrayList<>();
        Set<String> seenContent = new HashSet<>();
        int totalTokens = 0;
        boolean truncated = false;

        for (CandidateAccumulator acc : ordered) {
            String dedupKey = selectionDedupKey(acc.event);
            if (!dedupKey.isBlank() && !seenContent.add(dedupKey)) {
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
                    buildRecallPath(acc),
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
            return ContextPack.empty(effectiveCue, request.maxTokens());
        }
        return new ContextPack(effectiveCue, List.copyOf(selected), totalTokens, request.maxTokens(), truncated, false);
    }

    private static String selectionDedupKey(MemoryEvent event) {
        String contentKey = TextNormalizer.normalize(event.content());
        if (contentKey.isBlank()) {
            return "";
        }
        String entitiesKey = event.entities().stream()
                .map(TextNormalizer::normalize)
                .filter(s -> !s.isBlank())
                .sorted()
                .distinct()
                .reduce((a, b) -> a + "," + b)
                .orElse("");
        String dateKey = occurredDateKey(event.occurredTime());
        return contentKey + "|" + entitiesKey + "|" + dateKey;
    }

    private static String occurredDateKey(TemporalRange range) {
        if (range == null || range.start() == null) {
            return "";
        }
        ZoneId zone = ZoneId.systemDefault();
        LocalDate startDate = range.start().atZone(zone).toLocalDate();
        if (range.end() == null) {
            return startDate.toString();
        }
        LocalDate endDate = range.end().atZone(zone).toLocalDate();
        return startDate.equals(endDate) ? startDate.toString() : startDate + ".." + endDate;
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

        // First pass: mark superseded events and record the strongest pre-penalty score per topic
        Map<String, Double> maxSupersededScoreByTopic = new HashMap<>();
        Set<String> topicsWithLatestInEvidenced = new HashSet<>();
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
                topicsWithLatestInEvidenced.add(topic);
                continue;
            }
            if (latest.learnedAt().isAfter(acc.event.learnedAt())) {
                maxSupersededScoreByTopic.merge(topic, acc.finalScore, Math::max);
                acc.supersededByEventId = latest.id();
                acc.latestCorrectionContent = latest.content();
                acc.finalScore *= SUPERSEDED_PENALTY;
                acc.reasons.add("已被后续更正(" + latest.id() + ")");
            }
        }

        // Second pass: promote each topic's latest revision AT MOST ONCE (prevents multi-event boost stacking)
        Set<String> topicsToPromote = new LinkedHashSet<>(topicsWithLatestInEvidenced);
        topicsToPromote.addAll(maxSupersededScoreByTopic.keySet());
        for (String topic : topicsToPromote) {
            MemoryEvent latest = latestRevisionByTopic.get(topic);
            if (latest == null || !passesHardFilters(latest, request)) {
                continue;
            }
            double supersededMax = maxSupersededScoreByTopic.getOrDefault(topic, 0.0);
            CandidateAccumulator revisionAcc = evidenced.computeIfAbsent(
                    latest.id(),
                    ignored -> new CandidateAccumulator(latest)
            );
            revisionAcc.finalScore = Math.max(revisionAcc.finalScore, supersededMax) + CORRECTION_PROMOTION_BOOST;
            revisionAcc.reasons.add("时间轴最新更正置顶");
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
        if (!request.eventTypes().isEmpty() && !request.eventTypes().contains(event.eventType())) {
            return false;
        }
        if (!request.requiredTags().isEmpty() && !matchesAnyTag(event.tags(), request.requiredTags())) {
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

    private static boolean matchesAnyTag(List<String> eventTags, Set<String> requiredTags) {
        if (eventTags == null || eventTags.isEmpty()) {
            return false;
        }
        Set<String> normalizedEventTags = new HashSet<>();
        for (String tag : eventTags) {
            String norm = TextNormalizer.normalize(tag);
            if (!norm.isBlank()) {
                normalizedEventTags.add(norm);
            }
        }
        for (String required : requiredTags) {
            if (normalizedEventTags.contains(TextNormalizer.normalize(required))) {
                return true;
            }
        }
        return false;
    }

    private static List<String> buildRecallPath(CandidateAccumulator acc) {
        if (!acc.associativePath.isEmpty()) {
            return List.copyOf(new LinkedHashSet<>(acc.associativePath));
        }
        MemoryEvent event = acc.event;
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
        private double associativeScore;
        private double vectorSimilarity;
        private boolean temporalMatched;
        private final List<String> associativePath = new ArrayList<>();
        private final List<String> channels = new ArrayList<>();
        private final List<String> reasons = new ArrayList<>();
        private String supersededByEventId = "";
        private String latestCorrectionContent = "";

        private CandidateAccumulator(MemoryEvent event) {
            this.event = event;
        }
    }
}
