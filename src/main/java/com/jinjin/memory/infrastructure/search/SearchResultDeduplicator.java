package com.jinjin.memory.infrastructure.search;

import com.jinjin.memory.domain.SearchResult;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class SearchResultDeduplicator {
    private SearchResultDeduplicator() {
    }

    public static List<SearchResult> deduplicate(List<SearchResult> results, int limit) {
        Map<String, SearchResult> unique = new LinkedHashMap<>();
        for (SearchResult result : results) {
            String key = TextNormalizer.normalize(result.record().content());
            unique.putIfAbsent(key, result);
            if (unique.size() >= limit) {
                break;
            }
        }
        return List.copyOf(unique.values());
    }
}
