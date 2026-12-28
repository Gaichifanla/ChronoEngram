package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.infrastructure.search.RecallQueryNormalizer;
import com.jinjin.memory.infrastructure.util.StopWords;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Open-domain sparse encoder for associative memory.
 * Extracts bounded top-K high-specificity units (entities, topics, quoted concepts, ASCII identifiers,
 * and segmented Chinese phrases) without relying on hardcoded demo vocabularies.
 */
public class SparseUnitEncoder {
    public static final int MAX_UNITS_PER_EVENT = 16;

    private static final Pattern ABOUT_PATTERN = Pattern.compile("关于([^，。,.！？!?;；]{2,16})的");
    private static final Pattern BRACKET_CONCEPT_PATTERN = Pattern.compile("[《「『\"“]([^》」』\"”]{2,24})[》」』\"”]");
    private static final Pattern ASCII_TOKEN_PATTERN = Pattern.compile("\\b[A-Za-z][A-Za-z0-9._-]{1,28}\\b");
    private static final Pattern CHINESE_PHRASE_SPLIT = Pattern.compile(
            "[\\s，。,.！？!?;；：:、()（）\\[\\]{}<>《》「」『』\"'“”‘’/\\\\|\\-+=*~`@#%^&]+|"
                    + "(?:的是|已经|正在|因为|所以|但是|如果|而且|或者|以及|并且|通过|进行|使用|负责|导致|出现|发生|"
                    + "今天|昨天|明天|上周|本周|下周|刚才|目前|现在|最近|可以|需要|应该|准备|开始|完成|确认|更正|更新|知道|听说|发现|觉得|认为|"
                    + "的|了|在|是|和|与|把|被|给|对|从|向|将|于|也|都|就|还|又|很|太|会|要|去|来|到|着|过)"
    );

    private static final Set<String> EXTRA_STOP_WORDS = Set.of(
            "没有", "不是", "可以", "需要", "已经", "正在", "今天", "昨天", "明天", "上周", "下周", "本周",
            "目前", "现在", "最近", "刚才", "时候", "时间", "地方", "事情", "问题", "情况", "结果", "方面",
            "日常记忆", "未分类", "生活", "工作", "学习", "健康", "财务", "人际", "一般", "主要", "其他",
            "自己", "大家", "这里", "那里", "这样", "那样", "如何", "多少", "什么", "哪些", "哪个",
            "the", "and", "for", "with", "that", "this", "from", "have", "has", "was", "were", "are"
    );

    public List<EncodedUnit> encodeRecord(MemoryEvent record) {
        LinkedHashMap<String, EncodedUnit> units = new LinkedHashMap<>();

        // 1. High-specificity structured fields (deliberately exclude coarse SCHEMA hubs)
        for (String entity : record.entities()) {
            add(units, MemoryUnitType.ENTITY, entity, 1.0);
        }
        add(units, MemoryUnitType.CONCEPT, record.topicKey(), 0.96);
        add(units, MemoryUnitType.CONCEPT, record.conceptLabel(), 0.94);

        // 2. Quoted/bracketed concepts & explicit "关于X的"
        String content = record.content() == null ? "" : record.content();
        Matcher book = BRACKET_CONCEPT_PATTERN.matcher(content);
        while (book.find()) {
            add(units, MemoryUnitType.CONCEPT, book.group(1), 0.94);
        }
        Matcher about = ABOUT_PATTERN.matcher(content);
        while (about.find()) {
            add(units, MemoryUnitType.CONCEPT, about.group(1), 0.90);
        }

        // 3. Technical / ASCII / product identifiers (e.g. Redis, PostgreSQL, OOM, API-v2)
        Matcher ascii = ASCII_TOKEN_PATTERN.matcher(content);
        while (ascii.find()) {
            String token = ascii.group();
            if (!isStopWord(token)) {
                add(units, MemoryUnitType.ENTITY, token, 0.92);
            }
        }

        // 4. Open-domain Chinese content phrases segmented on punctuation & function words
        extractChinesePhrases(content, units);

        // 5. Fine-grained theme & tags (lower weight than concrete entities/concepts)
        if (record.themeLabel() != null && !record.themeLabel().isBlank()) {
            add(units, MemoryUnitType.THEME, record.themeLabel(), 0.62);
        }
        for (String tag : record.tags()) {
            add(units, MemoryUnitType.FEATURE, tag, 0.66);
        }

        if (units.isEmpty()) {
            add(units, MemoryUnitType.CONCEPT, conciseTitle(record.title()), 0.78);
        }

        // Enforce strict sparsity cap (top-K highest specificity units) to prevent O(n^2) synapse blowup
        return units.values().stream()
                .sorted(Comparator.comparingDouble(EncodedUnit::strength).reversed()
                        .thenComparingInt(u -> -u.label().length()))
                .limit(MAX_UNITS_PER_EVENT)
                .toList();
    }

    /**
     * Extracts normalized candidate lookup terms from a user query for indexed seed unit discovery.
     */
    public List<String> extractQueryTerms(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        String normalizedFull = TextNormalizer.normalize(query);
        String normalizedCue = RecallQueryNormalizer.normalize(query);
        if (normalizedCue.length() >= 2 && !isStopWord(normalizedCue)) {
            terms.add(normalizedCue);
        }

        Matcher ascii = ASCII_TOKEN_PATTERN.matcher(query);
        while (ascii.find()) {
            String norm = TextNormalizer.normalize(ascii.group());
            if (norm.length() >= 2 && !isStopWord(norm)) {
                terms.add(norm);
            }
        }
        Matcher bracket = BRACKET_CONCEPT_PATTERN.matcher(query);
        while (bracket.find()) {
            String norm = TextNormalizer.normalize(bracket.group(1));
            if (norm.length() >= 2 && !isStopWord(norm)) {
                terms.add(norm);
            }
        }

        for (String raw : CHINESE_PHRASE_SPLIT.split(query)) {
            String cleaned = TextNormalizer.normalize(raw);
            if (cleaned.length() >= 2 && !isStopWord(cleaned)) {
                terms.add(cleaned);
                // Generate focused 2..4-char sub-terms for longer Chinese clauses so seed lookup hits entity/concept units
                if (cleaned.length() >= 3 && isMostlyChinese(cleaned)) {
                    int maxLen = Math.min(4, cleaned.length());
                    for (int len = maxLen; len >= 2; len--) {
                        for (int i = 0; i <= cleaned.length() - len; i++) {
                            String sub = cleaned.substring(i, i + len);
                            if (!isStopWord(sub)) {
                                terms.add(sub);
                            }
                        }
                    }
                }
            }
        }

        // Also include normalized sub-grams from normalizedCue if query had no separators
        if (terms.size() < 4 && normalizedFull.length() >= 2) {
            int maxLen = Math.min(4, normalizedFull.length());
            for (int len = maxLen; len >= 2; len--) {
                for (int i = 0; i <= normalizedFull.length() - len && terms.size() < 40; i++) {
                    String sub = normalizedFull.substring(i, i + len);
                    if (!isStopWord(sub)) {
                        terms.add(sub);
                    }
                }
            }
        }
        return List.copyOf(terms);
    }

    /**
     * Scores candidate known units retrieved from the database against the query.
     */
    public List<EncodedUnit> scoreSeedUnits(String query, List<MemoryUnit> candidateUnits) {
        if (query == null || query.isBlank() || candidateUnits == null || candidateUnits.isEmpty()) {
            return List.of();
        }
        String normalizedQuery = TextNormalizer.normalize(query);
        String normalizedCue = RecallQueryNormalizer.normalize(query);
        Set<String> queryTerms = new LinkedHashSet<>(extractQueryTerms(query));

        Map<String, EncodedUnit> seeds = new LinkedHashMap<>();
        for (MemoryUnit unit : candidateUnits) {
            String normLabel = TextNormalizer.normalize(unit.label());
            if (normLabel.length() < 2 || isStopWord(normLabel)) {
                continue;
            }
            double matchFactor = 0.0;
            if (queryTerms.contains(normLabel)) {
                matchFactor = 1.0;
            } else if (normalizedQuery.contains(normLabel) || normalizedCue.contains(normLabel)) {
                matchFactor = 0.95;
            } else if (normLabel.contains(normalizedCue) && normalizedCue.length() >= 2) {
                matchFactor = 0.85;
            } else {
                double sim = Math.max(
                        bigramJaccard(normalizedCue, normLabel),
                        bigramJaccard(normalizedQuery, normLabel)
                );
                if (sim >= 0.34) {
                    matchFactor = sim * 0.78;
                }
            }
            if (matchFactor > 0.0) {
                double strength = matchFactor * cueStrength(unit.type());
                add(seeds, unit.type(), unit.label(), strength);
            }
        }
        return seeds.values().stream()
                .sorted(Comparator.comparingDouble(EncodedUnit::strength).reversed())
                .limit(12)
                .toList();
    }

    private void extractChinesePhrases(String content, Map<String, EncodedUnit> units) {
        for (String chunk : CHINESE_PHRASE_SPLIT.split(content)) {
            String trimmed = chunk.trim();
            String norm = TextNormalizer.normalize(trimmed);
            if (norm.length() < 2 || isStopWord(norm) || norm.matches("\\d+")) {
                continue;
            }
            if (!isMostlyChinese(norm)) {
                continue;
            }
            if (norm.length() <= 8) {
                double strength = norm.length() >= 3 ? 0.80 : 0.74;
                add(units, MemoryUnitType.FEATURE, trimmed, strength);
            } else {
                // Split long unpunctuated Chinese run into compact overlapping 3-4 char phrases (capped)
                int added = 0;
                for (int i = 0; i <= trimmed.length() - 3 && added < 4; i += 2) {
                    int end = Math.min(trimmed.length(), i + 4);
                    String sub = trimmed.substring(i, end);
                    if (sub.length() >= 2 && !isStopWord(TextNormalizer.normalize(sub))) {
                        add(units, MemoryUnitType.FEATURE, sub, 0.72);
                        added++;
                    }
                }
            }
        }
    }

    private void add(Map<String, EncodedUnit> units, MemoryUnitType type, String rawLabel, double strength) {
        if (rawLabel == null) {
            return;
        }
        String label = rawLabel.trim().replace("...", "");
        String key = TextNormalizer.normalize(label);
        if (key.length() < 2 || key.length() > 32 || isStopWord(key)) {
            return;
        }
        EncodedUnit current = units.get(key);
        if (current == null || strength > current.strength()) {
            units.put(key, new EncodedUnit(type, label, strength));
        }
    }

    private boolean isStopWord(String normalized) {
        return normalized.isBlank()
                || StopWords.contains(normalized)
                || EXTRA_STOP_WORDS.contains(normalized);
    }

    private static boolean isMostlyChinese(String text) {
        int han = 0;
        for (int i = 0; i < text.length(); i++) {
            if (Character.UnicodeScript.of(text.charAt(i)) == Character.UnicodeScript.HAN) {
                han++;
            }
        }
        return han >= 2 && han * 2 >= text.length();
    }

    private double cueStrength(MemoryUnitType type) {
        return switch (type) {
            case ENTITY -> 1.05;
            case CONCEPT -> 1.0;
            case FEATURE -> 0.82;
            case THEME -> 0.68;
            case SCHEMA -> 0.40;
        };
    }

    private String conciseTitle(String title) {
        String value = title == null ? "" : title.trim();
        int punctuation = value.indexOf('：');
        if (punctuation >= 0 && punctuation + 1 < value.length()) {
            value = value.substring(punctuation + 1);
        }
        return value.length() <= 16 ? value : value.substring(0, 16);
    }

    private static double bigramJaccard(String left, String right) {
        if (left == null || right == null || left.length() < 2 || right.length() < 2) {
            return left != null && left.equals(right) ? 1.0 : 0.0;
        }
        Set<String> leftPairs = new LinkedHashSet<>();
        for (int i = 0; i < left.length() - 1; i++) {
            leftPairs.add(left.substring(i, i + 2));
        }
        Set<String> rightPairs = new LinkedHashSet<>();
        for (int i = 0; i < right.length() - 1; i++) {
            rightPairs.add(right.substring(i, i + 2));
        }
        long intersection = 0;
        for (String pair : rightPairs) {
            if (leftPairs.contains(pair)) {
                intersection++;
            }
        }
        long union = leftPairs.size() + rightPairs.size() - intersection;
        return union == 0 ? 0.0 : (double) intersection / union;
    }
}
