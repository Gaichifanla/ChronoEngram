package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.infrastructure.util.Json;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

public class JsonlMemoryTimelineRepository implements MemoryTimelineRepository {
    private final Path relationsFile;

    public JsonlMemoryTimelineRepository(Path directory) {
        this.relationsFile = directory.resolve("relations.jsonl");
    }

    @Override
    public List<MemoryEventRelation> loadRelations() throws IOException {
        return JsonlFileStore.readLines(relationsFile, this::fromJson);
    }

    @Override
    public void append(MemoryEventRelation relation) throws IOException {
        JsonlFileStore.appendLine(relationsFile, toJson(relation));
    }

    @Override
    public void replaceAll(List<MemoryEventRelation> relations) throws IOException {
        List<String> lines = relations == null ? List.of() : relations.stream().map(this::toJson).toList();
        JsonlFileStore.writeLines(relationsFile, lines);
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
