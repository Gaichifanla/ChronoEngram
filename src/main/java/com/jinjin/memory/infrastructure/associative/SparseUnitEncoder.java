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

    private static final Set<String> TWO_CHAR_SPLIT_WORDS = Set.of(
            "的是", "已经", "正在", "因为", "所以", "但是", "如果", "而且", "或者", "以及", "并且",
            "通过", "进行", "使用", "负责", "导致", "出现", "发生",
            "今天", "昨天", "明天", "上周", "本周", "下周", "刚才", "目前", "现在", "最近",
            "可以", "需要", "应该", "准备", "开始", "完成", "确认", "更正", "更新",
            "知道", "听说", "发现", "觉得", "认为"
    );

    private static final Set<String> EXTRA_STOP_WORDS = Set.of(
            "没有", "不是", "可以", "需要", "已经", "正在", "今天", "昨天", "明天", "上周", "下周", "本周",
            "目前", "现在", "最近", "刚才", "时候", "时间", "地方", "事情", "问题", "情况", "结果", "方面",
            "日常记忆", "未分类", "生活", "工作", "学习", "健康", "财务", "人际", "一般", "主要", "其他",
            "自己", "大家", "这里", "那里", "这样", "那样", "如何", "多少", "什么", "哪些", "哪个",
            "the", "and", "for", "with", "that", "this", "from", "have", "has", "was", "were", "are"
    );

    public List<EncodedUnit> encodeRecord(MemoryEvent record) {
        LinkedHashMap<String, EncodedUnit> units = new LinkedHashMap<>(24);

        // 1. High-specificity structured fields (deliberately exclude coarse SCHEMA hubs)
        for (String entity : record.entities()) {
            add(units, MemoryUnitType.ENTITY, entity, 1.0);
        }
        add(units, MemoryUnitType.CONCEPT, record.topicKey(), 0.96);
        add(units, MemoryUnitType.CONCEPT, record.conceptLabel(), 0.94);

        // 2. Quoted/bracketed concepts, explicit "关于X的", and ASCII identifiers (zero-regex O(N) scan)
        String content = record.content() == null ? "" : record.content();
        if (!content.isEmpty()) {
            scanStructuredContent(content, units);
            // 3. Open-domain Chinese content phrases segmented on punctuation & function words (zero-regex O(N))
            extractChinesePhrases(content, units);
        }

        // 4. Fine-grained theme & tags (lower weight than concrete entities/concepts)
        if (record.themeLabel() != null && !record.themeLabel().isBlank()) {
            add(units, MemoryUnitType.THEME, record.themeLabel(), 0.52);
        }
        for (String tag : record.tags()) {
            add(units, MemoryUnitType.FEATURE, tag, 0.56);
        }

        if (units.isEmpty()) {
            add(units, MemoryUnitType.CONCEPT, conciseTitle(record.title()), 0.78);
        }

        // Enforce strict sparsity cap (top-K highest specificity units) to prevent O(n^2) synapse blowup
        if (units.size() <= MAX_UNITS_PER_EVENT) {
            List<EncodedUnit> out = new ArrayList<>(units.values());
            out.sort(Comparator.comparingDouble(EncodedUnit::strength).reversed()
                    .thenComparingInt(u -> -u.label().length()));
            return out;
        }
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

        scanAsciiTokens(query, token -> {
            String norm = TextNormalizer.normalize(token);
            if (norm.length() >= 2 && !isStopWord(norm)) {
                terms.add(norm);
            }
        });
        scanBracketConcepts(query, concept -> {
            String norm = TextNormalizer.normalize(concept);
            if (norm.length() >= 2 && !isStopWord(norm)) {
                terms.add(norm);
            }
        });

        for (String raw : splitChinesePhrases(query)) {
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

    private void scanStructuredContent(String content, Map<String, EncodedUnit> units) {
        scanBracketConcepts(content, concept -> add(units, MemoryUnitType.CONCEPT, concept, 0.94));
        // Scan "关于...的"
        int len = content.length();
        int idx = content.indexOf("关于");
        while (idx >= 0 && idx + 4 < len) {
            int start = idx + 2;
            int maxEnd = Math.min(len, start + 17);
            int foundEnd = -1;
            for (int j = start; j < maxEnd; j++) {
                char c = content.charAt(j);
                if (c == '的') {
                    if (j - start >= 2) {
                        foundEnd = j;
                    }
                    break;
                }
                if (c == '，' || c == '。' || c == ',' || c == '.' || c == '！' || c == '？'
                        || c == '!' || c == '?' || c == ';' || c == '；') {
                    break;
                }
            }
            if (foundEnd > start) {
                add(units, MemoryUnitType.CONCEPT, content.substring(start, foundEnd), 0.90);
                idx = content.indexOf("关于", foundEnd + 1);
            } else {
                idx = content.indexOf("关于", start);
            }
        }
        scanAsciiTokens(content, token -> {
            if (!isStopWord(token)) {
                add(units, MemoryUnitType.ENTITY, token, 0.92);
            }
        });
    }

    private static void scanBracketConcepts(String text, java.util.function.Consumer<String> consumer) {
        int len = text.length();
        for (int i = 0; i < len - 3; i++) {
            char open = text.charAt(i);
            if (open == '《' || open == '「' || open == '『' || open == '"' || open == '“') {
                int maxEnd = Math.min(len, i + 26);
                for (int j = i + 1; j < maxEnd; j++) {
                    char close = text.charAt(j);
                    if (close == '》' || close == '」' || close == '』' || close == '"' || close == '”') {
                        int span = j - (i + 1);
                        if (span >= 2 && span <= 24) {
                            consumer.accept(text.substring(i + 1, j));
                        }
                        i = j;
                        break;
                    }
                }
            }
        }
    }

    private static void scanAsciiTokens(String text, java.util.function.Consumer<String> consumer) {
        int len = text.length();
        int i = 0;
        while (i < len) {
            char ch = text.charAt(i);
            if (isAsciiLetter(ch) && (i == 0 || !isWordChar(text.charAt(i - 1)))) {
                int start = i;
                int j = i + 1;
                while (j < len && (j - start) < 29 && isAsciiTokenBody(text.charAt(j))) {
                    j++;
                }
                // Trim trailing punctuation like '.' or '-' if followed by boundary
                int end = j;
                while (end > start && (text.charAt(end - 1) == '.' || text.charAt(end - 1) == '-')) {
                    end--;
                }
                if (end - start >= 2 && (end == len || !isWordChar(text.charAt(end)))) {
                    consumer.accept(text.substring(start, end));
                }
                i = j;
            } else {
                i++;
            }
        }
    }

    private static List<String> splitChinesePhrases(String content) {
        int len = content.length();
        List<String> parts = new ArrayList<>(12);
        int start = 0;
        int i = 0;
        while (i < len) {
            char ch = content.charAt(i);
            int skip = 0;
            if (isDelimiterChar(ch)) {
                skip = 1;
            } else if (i + 1 < len && couldStartTwoCharSplit(ch)
                    && TWO_CHAR_SPLIT_WORDS.contains(content.substring(i, i + 2))) {
                skip = 2;
            } else if (isSingleStopChar(ch)) {
                skip = 1;
            }
            if (skip > 0) {
                if (i > start) {
                    parts.add(content.substring(start, i));
                }
                i += skip;
                start = i;
            } else {
                i++;
            }
        }
        if (start < len) {
            parts.add(content.substring(start));
        }
        return parts;
    }

    private static boolean isDelimiterChar(char ch) {
        if (ch <= ' ') {
            return true;
        }
        return switch (ch) {
            case '，', '。', ',', '.', '！', '？', '!', '?', ';', '；', '：', ':', '、',
                 '(', ')', '（', '）', '[', ']', '{', '}', '<', '>', '《', '》', '「', '」', '『', '』',
                 '"', '\'', '“', '”', '‘', '’', '/', '\\', '|', '-', '+', '=', '*', '~', '`', '@', '#', '%', '^', '&' -> true;
            default -> false;
        };
    }

    private static boolean isSingleStopChar(char ch) {
        return switch (ch) {
            case '的', '了', '在', '是', '和', '与', '把', '被', '给', '对', '从', '向',
                 '将', '于', '也', '都', '就', '还', '又', '很', '太', '会', '要', '去', '来', '到', '着', '过' -> true;
            default -> false;
        };
    }

    private static boolean couldStartTwoCharSplit(char ch) {
        return switch (ch) {
            case '的', '已', '正', '因', '所', '但', '如', '而', '或', '以', '并', '通', '进', '使', '负', '导', '出', '发',
                 '今', '昨', '明', '上', '本', '下', '刚', '目', '现', '最', '可', '需', '应', '准', '开', '完', '确', '更',
                 '知', '听', '觉', '认' -> true;
            default -> false;
        };
    }

    private static boolean isAsciiLetter(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    private static boolean isWordChar(char ch) {
        return isAsciiLetter(ch) || (ch >= '0' && ch <= '9') || ch == '_';
    }

    private static boolean isAsciiTokenBody(char ch) {
        return isWordChar(ch) || ch == '.' || ch == '-';
    }

    private void extractChinesePhrases(String content, Map<String, EncodedUnit> units) {
        for (String chunk : splitChinesePhrases(content)) {
            String trimmed = chunk.trim();
            if (trimmed.length() < 2) {
                continue;
            }
            String norm = TextNormalizer.normalize(trimmed);
            if (norm.length() < 2 || isStopWord(norm) || isAllDigits(norm)) {
                continue;
            }
            if (!isMostlyChinese(norm)) {
                continue;
            }
            if (norm.length() <= 8) {
                double strength = norm.length() >= 3 ? 0.62 : 0.58;
                add(units, MemoryUnitType.FEATURE, trimmed, strength);
            } else {
                // Split long unpunctuated Chinese run into compact overlapping 3-4 char phrases (capped)
                int added = 0;
                for (int i = 0; i <= trimmed.length() - 3 && added < 4; i += 2) {
                    int end = Math.min(trimmed.length(), i + 4);
                    String sub = trimmed.substring(i, end);
                    String subNorm = TextNormalizer.normalize(sub);
                    if (subNorm.length() >= 2
                            && !isAllDigits(subNorm)
                            && isMostlyChinese(subNorm)
                            && !isStopWord(subNorm)) {
                        add(units, MemoryUnitType.FEATURE, sub, 0.54);
                        added++;
                    }
                }
            }
        }
    }

    private static boolean isAllDigits(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private void add(Map<String, EncodedUnit> units, MemoryUnitType type, String rawLabel, double strength) {
        if (rawLabel == null || rawLabel.isEmpty()) {
            return;
        }
        String label = rawLabel.trim();
        if (label.contains("...")) {
            label = label.replace("...", "");
        }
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
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if ((ch >= '\u4E00' && ch <= '\u9FFF') || (ch >= '\u3400' && ch <= '\u4DBF')) {
                han++;
            }
        }
        return han >= 2 && han * 2 >= len;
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
