package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.infrastructure.util.Json;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

public class JsonlMemoryTimelineRepository implements MemoryTimelineRepository {
    private final Path relationsFile;
    private final Object ioLock = new Object();

    public JsonlMemoryTimelineRepository(Path directory) {
        this.relationsFile = directory.resolve("relations.jsonl");
    }

    @Override
    public List<MemoryEventRelation> loadRelations() throws IOException {
        synchronized (ioLock) {
            return JsonlFileStore.readLines(relationsFile, this::fromJson);
        }
    }

    @Override
    public void append(MemoryEventRelation relation) throws IOException {
        if (relation == null) {
            return;
        }
        synchronized (ioLock) {
            List<MemoryEventRelation> existing = JsonlFileStore.readLines(relationsFile, this::fromJson);
            for (MemoryEventRelation item : existing) {
                if (item.fromEventId().equals(relation.fromEventId())
                        && item.toEventId().equals(relation.toEventId())
                        && item.type() == relation.type()) {
                    return;
                }
            }
            JsonlFileStore.appendLine(relationsFile, toJson(relation));
        }
    }

    @Override
    public void replaceAll(List<MemoryEventRelation> relations) throws IOException {
        synchronized (ioLock) {
            List<String> lines = relations == null ? List.of() : relations.stream().map(this::toJson).toList();
            JsonlFileStore.writeLines(relationsFile, lines);
        }
    }

    @Override
    public void deleteRelationsForEvent(String eventId) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        synchronized (ioLock) {
            List<MemoryEventRelation> existing = JsonlFileStore.readLines(relationsFile, this::fromJson);
            List<MemoryEventRelation> remaining = existing.stream()
                    .filter(rel -> !eventId.equals(rel.fromEventId()) && !eventId.equals(rel.toEventId()))
                    .toList();
            if (remaining.size() != existing.size()) {
                JsonlFileStore.writeLines(relationsFile, remaining.stream().map(this::toJson).toList());
            }
        }
    }

    private String toJson(MemoryEventRelation relation) {
        return "{" +
                "\"id\":\"" + Json.escape(relation.id()) + "\"," +
                "\"topicKey\":\"" + Json.escape(relation.topicKey()) + "\"," +
                "\"fromEventId\":\"" + Json.escape(relation.fromEventId()) + "\"," +
                "\"toEventId\":\"" + Json.escape(relation.toEventId()) + "\"," +
                "\"type\":\"" + relation.type() + "\"," +
                "\"confidence\":" + relation.confidence() + "}";
    }

    private MemoryEventRelation fromJson(String json) {
        return new MemoryEventRelation(
                Json.readString(json, "id"),
                Json.readString(json, "topicKey"),
                Json.readString(json, "fromEventId"),
                Json.readString(json, "toEventId"),
                EventRelationType.valueOf(Json.readString(json, "type")),
                Json.readDouble(json, "confidence", 1.0)
        );
    }
}
