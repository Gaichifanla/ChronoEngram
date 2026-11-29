package com.jinjin.memory.domain;

import java.util.List;

/**
 * Structured write request allowing callers (e.g. LLMs via MCP) to supply optional
 * topic, eventType, entities, and source hints without extra server-side LLM calls.
 */
public record AddMemoryRequest(
        String content,
        String topicKey,
        EventType eventType,
        List<String> entities,
        String source
) {
    public AddMemoryRequest {
        content = content == null ? "" : content.trim();
        topicKey = topicKey == null ? "" : topicKey.trim();
        entities = entities == null ? List.of() : entities.stream()
                .filter(e -> e != null && !e.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        source = source == null ? "" : source.trim();
    }

    public static AddMemoryRequest of(String content) {
        return new AddMemoryRequest(content, "", null, List.of(), "");
    }
}
