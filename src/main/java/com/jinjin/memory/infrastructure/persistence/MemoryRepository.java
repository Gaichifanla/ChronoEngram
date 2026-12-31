package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.MemoryEvent;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface MemoryRepository {
    void append(MemoryEvent record) throws IOException;

    void appendAll(List<MemoryEvent> records) throws IOException;

    List<MemoryEvent> load() throws IOException;

    void rewrite(List<MemoryEvent> records) throws IOException;

    default Map<String, MemoryEvent> findByIds(Collection<String> ids) throws IOException {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        Set<String> wanted = new LinkedHashSet<>(ids);
        Map<String, MemoryEvent> result = new LinkedHashMap<>();
        for (MemoryEvent record : load()) {
            if (!record.deleted() && wanted.contains(record.id())) {
                result.put(record.id(), record);
            }
        }
        return result;
    }

    default Optional<MemoryEvent> findByIdPrefix(String idPrefix) throws IOException {
        return load().stream()
                .filter(record -> !record.deleted())
                .filter(record -> record.id().startsWith(idPrefix))
                .findFirst();
    }

    default Optional<MemoryEvent> findLatestByTopic(String topicKey) throws IOException {
        if (topicKey == null || topicKey.isBlank()) {
            return Optional.empty();
        }
        return load().stream()
                .filter(record -> !record.deleted())
                .filter(record -> topicKey.equals(record.topicKey()))
                .max(Comparator.comparing(MemoryEvent::learnedAt));
    }

    default List<MemoryEvent> findRecent(int limit) throws IOException {
        int safeLimit = Math.max(1, limit);
        return load().stream()
                .filter(record -> !record.deleted())
                .sorted(Comparator.comparing(MemoryEvent::learnedAt).reversed())
                .limit(safeLimit)
                .toList();
    }

    default List<MemoryEvent> findLearnedAfter(Instant watermark, int limit) throws IOException {
        int safeLimit = Math.max(1, limit);
        return load().stream()
                .filter(record -> !record.deleted())
                .filter(record -> watermark == null || record.learnedAt().isAfter(watermark))
                .sorted(Comparator.comparing(MemoryEvent::learnedAt))
                .limit(safeLimit)
                .toList();
    }

    default List<MemoryEvent> findByTopicKeys(Collection<String> topicKeys) throws IOException {
        if (topicKeys == null || topicKeys.isEmpty()) {
            return List.of();
        }
        Set<String> wanted = new LinkedHashSet<>(topicKeys);
        return load().stream()
                .filter(record -> !record.deleted())
                .filter(record -> wanted.contains(record.topicKey()))
                .sorted(Comparator.comparing((MemoryEvent e) -> e.occurredTime().start())
                        .thenComparing(MemoryEvent::learnedAt))
                .toList();
    }

    default boolean softDelete(String id) throws IOException {
        List<MemoryEvent> all = load();
        boolean found = all.stream().anyMatch(record -> record.id().equals(id) && !record.deleted());
        if (!found) {
            return false;
        }
        List<MemoryEvent> updated = all.stream()
                .map(record -> record.id().equals(id)
                        ? new MemoryEvent(
                                record.id(), record.topicKey(), record.eventType(), record.title(),
                                record.content(), record.tags(), record.entities(), record.schemaLabel(),
                                record.themeLabel(), record.conceptLabel(), record.embedding(),
                                record.occurredTime(), record.learnedAt(), record.source(),
                                record.confidence(), true)
                        : record)
                .toList();
        rewrite(updated);
        return true;
    }

    default int updateEmbeddings(Map<String, List<Double>> embeddingsById) throws IOException {
        if (embeddingsById == null || embeddingsById.isEmpty()) {
            return 0;
        }
        List<MemoryEvent> all = load();
        int updatedCount = 0;
        List<MemoryEvent> rewritten = new ArrayList<>(all.size());
        for (MemoryEvent record : all) {
            List<Double> vector = embeddingsById.get(record.id());
            if (vector != null && !vector.isEmpty()) {
                rewritten.add(new MemoryEvent(
                        record.id(), record.topicKey(), record.eventType(), record.title(),
                        record.content(), record.tags(), record.entities(), record.schemaLabel(),
                        record.themeLabel(), record.conceptLabel(), vector,
                        record.occurredTime(), record.learnedAt(), record.source(),
                        record.confidence(), record.deleted()
                ));
                updatedCount++;
            } else {
                rewritten.add(record);
            }
        }
        if (updatedCount > 0) {
            rewrite(rewritten);
        }
        return updatedCount;
    }
}
