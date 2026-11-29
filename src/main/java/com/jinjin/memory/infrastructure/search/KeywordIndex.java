package com.jinjin.memory.infrastructure.search;

import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.infrastructure.util.Json;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.util.HashSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 轻量倒排索引：reindex 时构建，search 时先收窄候选记忆 ID。
 */
public class KeywordIndex {
    private static final int MAX_POSTINGS_PER_TERM = 5_000;
    private final Map<String, Set<String>> inverted;

    public KeywordIndex(Map<String, Set<String>> inverted) {
        this.inverted = inverted;
    }

    public static KeywordIndex build(List<MemoryEvent> records) {
        Map<String, Set<String>> inverted = new LinkedHashMap<>();
        Set<String> saturatedTerms = new HashSet<>();
        for (MemoryEvent record : records) {
            if (record.deleted()) {
                continue;
            }
            LinkedHashSet<String> terms = new LinkedHashSet<>();
            terms.addAll(QueryTerms.from(record.title()).terms());
            terms.addAll(QueryTerms.from(record.content()).terms());
            terms.addAll(QueryTerms.from(record.topicKey()).terms());
            for (String tag : record.tags()) {
                terms.add(TextNormalizer.normalize(tag));
            }
            for (String entity : record.entities()) {
                terms.add(TextNormalizer.normalize(entity));
            }
            if (!record.schemaLabel().isBlank()) {
                terms.add(TextNormalizer.normalize(record.schemaLabel()));
            }
            if (!record.themeLabel().isBlank()) {
                terms.add(TextNormalizer.normalize(record.themeLabel()));
            }
            if (!record.conceptLabel().isBlank()) {
                terms.add(TextNormalizer.normalize(record.conceptLabel()));
            }
            for (String term : terms) {
                if (term.length() < 2 || saturatedTerms.contains(term)) {
                    continue;
                }
                Set<String> postings = inverted.computeIfAbsent(term, ignored -> new HashSet<>());
                postings.add(record.id());
                if (postings.size() > MAX_POSTINGS_PER_TERM) {
                    inverted.remove(term);
                    saturatedTerms.add(term);
                }
            }
        }
        return new KeywordIndex(inverted);
    }

    public Set<String> candidateIds(String query, int maxIds) {
        QueryTerms terms = QueryTerms.from(query);
        Set<String> ids = new LinkedHashSet<>();
        List<Set<String>> postings = terms.terms().stream()
                .map(inverted::get)
                .filter(java.util.Objects::nonNull)
                .sorted(Comparator.comparingInt(Set::size))
                .toList();
        for (Set<String> posting : postings) {
            for (String id : posting) {
                ids.add(id);
                if (ids.size() >= maxIds) {
                    return ids;
                }
            }
        }
        return ids;
    }

    public boolean isEmpty() {
        return inverted.isEmpty();
    }

    public long termCount() {
        return inverted.size();
    }

    public void save(Path file) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, Set<String>> entry : inverted.entrySet()) {
                writer.write("{\"term\":\"");
                writer.write(Json.escape(entry.getKey()));
                writer.write("\",\"ids\":");
                writer.write(Json.writeArray(List.copyOf(entry.getValue())));
                writer.write("}");
                writer.newLine();
            }
        }
    }

    public static KeywordIndex load(Path file) throws IOException {
        if (!Files.exists(file)) {
            return new KeywordIndex(Map.of());
        }
        Map<String, Set<String>> inverted = new LinkedHashMap<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String term = Json.readString(line, "term");
                List<String> ids = Json.readArray(line, "ids");
                inverted.put(term, new HashSet<>(ids));
            }
        }
        return new KeywordIndex(inverted);
    }
}
