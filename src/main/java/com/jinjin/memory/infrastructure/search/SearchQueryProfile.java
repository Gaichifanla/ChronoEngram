package com.jinjin.memory.infrastructure.search;

import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class SearchQueryProfile {
    private final String normalized;
    private final boolean asksLatest;
    private final boolean asksConfirmation;
    private final boolean asksOccurrence;
    private final boolean asksLearnedTime;

    private SearchQueryProfile(String query) {
        this.normalized = RecallQueryNormalizer.normalize(query);
        this.asksLatest = containsAny(query, "最终", "最新", "后来核定", "最终版本", "现在确认", "准确的关键细节");
        this.asksConfirmation = containsAny(query, "确认", "证实", "核实");
        this.asksOccurrence = containsAny(query, "实际发生", "发生在什么时候", "哪天发生", "时间", "哪年", "何时");
        this.asksLearnedTime = containsAny(query, "什么时候知道", "何时得知", "什么时候得知");
    }

    static SearchQueryProfile of(String query) {
        return new SearchQueryProfile(query == null ? "" : query);
    }

    int normalizedLength() {
        return normalized.length();
    }

    double lexicalScore(MemoryEvent event, List<String> reasons) {
        String content = TextNormalizer.normalize(event.content());
        String title = TextNormalizer.normalize(event.title());
        String topic = TextNormalizer.normalize(event.topicKey());
        String searchable = topic + title + content + String.join("", event.tags())
                + String.join("", event.entities()) + event.schemaLabel() + event.themeLabel() + event.conceptLabel();

        double score = 0;
        if (!normalized.isBlank() && content.contains(normalized)) {
            score += 10;
            reasons.add("原文完整命中");
        }
        double textCoverage = ngramCoverage(normalized, TextNormalizer.normalize(searchable), 2);
        double topicCoverage = ngramCoverage(normalized, topic, 2);
        score += textCoverage * 28.0 + topicCoverage * 18.0;
        if (textCoverage >= 0.45) {
            reasons.add(String.format("线索覆盖 %.0f%%", textCoverage * 100));
        }
        if (topicCoverage >= 0.30) {
            reasons.add(String.format("主题覆盖 %.0f%%", topicCoverage * 100));
        }

        for (String entity : event.entities()) {
            String value = TextNormalizer.normalize(entity);
            if (value.length() >= 2 && normalized.contains(value)) {
                score += Math.min(5.0, 1.5 + value.length() * 0.5);
                reasons.add("实体命中“" + entity + "”");
            }
        }
        score += eventIntentBoost(event, reasons);
        return Math.max(0, score);
    }

    double nodeScore(String label, String summary) {
        String nodeText = TextNormalizer.normalize(label + summary);
        return ngramCoverage(normalized, nodeText, 2) * 18.0
                + ngramCoverage(normalized, TextNormalizer.normalize(label), 2) * 12.0;
    }

    double traceScore(MemoryEvent event) {
        String searchable = TextNormalizer.normalize(event.topicKey() + event.title() + event.content());
        return ngramCoverage(normalized, searchable, 2) * 24.0 + eventIntentBoost(event, null);
    }

    boolean hasSufficientEvidence(MemoryEvent event) {
        String topic = TextNormalizer.normalize(event.topicKey());
        String content = TextNormalizer.normalize(event.content());
        String searchable = TextNormalizer.normalize(
                event.topicKey() + event.title() + event.content() + String.join("", event.tags())
                        + String.join("", event.entities()) + event.schemaLabel()
                        + event.themeLabel() + event.conceptLabel()
        );
        if (normalized.isBlank()) {
            return false;
        }
        if (content.contains(normalized) || topic.contains(normalized)) {
            return true;
        }
        if (normalized.length() <= 2) {
            return searchable.contains(normalized);
        }
        return ngramCoverage(normalized, searchable, 2) >= 0.45
                || ngramCoverage(normalized, topic, 2) >= 0.50
                || hasCommonSubstring(normalized, searchable, 4);
    }

    private double eventIntentBoost(MemoryEvent event, List<String> reasons) {
        double boost = 0;
        if (asksLatest) {
            boost += switch (event.eventType()) {
                case CORRECTION -> 24;
                case UPDATE -> 20;
                case CONFIRMATION -> 7;
                default -> -4;
            };
        } else if (asksConfirmation) {
            boost += event.eventType() == EventType.CONFIRMATION ? 16 : 0;
        }
        if (asksOccurrence || asksLearnedTime) {
            boost += event.eventType() == EventType.OBSERVATION ? 12 : -5;
        }
        if (reasons != null && boost > 0) {
            reasons.add("事件版本匹配“" + event.eventType() + "”");
        }
        return boost;
    }

    private static double ngramCoverage(String query, String candidate, int size) {
        if (query.isBlank() || candidate.isBlank()) {
            return 0;
        }
        Set<String> queryGrams = grams(query, size);
        if (queryGrams.isEmpty()) {
            return candidate.contains(query) ? 1.0 : 0.0;
        }
        Set<String> candidateGrams = grams(candidate, size);
        long matched = queryGrams.stream().filter(candidateGrams::contains).count();
        return (double) matched / queryGrams.size();
    }

    private static Set<String> grams(String value, int size) {
        Set<String> values = new HashSet<>();
        for (int i = 0; i <= value.length() - size; i++) {
            String gram = value.substring(i, i + size);
            if (!gram.isBlank()) {
                values.add(gram);
            }
        }
        return values;
    }

    private static boolean hasCommonSubstring(String query, String candidate, int size) {
        if (query.length() < size || candidate.length() < size) {
            return false;
        }
        for (int i = 0; i <= query.length() - size; i++) {
            if (candidate.contains(query.substring(i, i + size))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String value, String... needles) {
        for (String needle : needles) {
            if (value.contains(needle)) {
                return true;
            }
        }
        return false;
    }

}
