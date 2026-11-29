package com.jinjin.memory.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jinjin.memory.api.MemoryEngine;
import com.jinjin.memory.domain.AddMemoryRequest;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.mcp.core.AbstractMcpTool;
import com.jinjin.memory.mcp.core.JsonSchemaBuilder;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

public final class MemoryAddTool extends AbstractMcpTool<MemoryAddTool.Request, MemoryAddTool.Response> {
    private final MemoryEngine engine;

    public MemoryAddTool(MemoryEngine engine) {
        super(Request.class);
        this.engine = engine;
    }

    @Override
    public String name() {
        return "memory_add";
    }

    @Override
    public String description() {
        return "Store a single atomic, immutable bi-temporal memory event. "
                + "Split complex conversations into one atomic fact per call. "
                + "When confirming, updating, or correcting a prior memory, pass the exact same 'topic' "
                + "and set 'event_type' to CONFIRMATION, UPDATE, or CORRECTION so timeline chaining works accurately.";
    }

    @Override
    public ObjectNode inputSchema(ObjectMapper mapper) {
        return JsonSchemaBuilder.object(mapper)
                .stringField(
                        "content",
                        "Atomic natural language memory fact (e.g. '订单服务计划2026年12月20日从MySQL迁到PostgreSQL。')",
                        true
                )
                .stringField(
                        "topic",
                        "Optional canonical topic key (e.g. '订单服务迁移', '张三离职'). Reuse the same topic when correcting/updating.",
                        false
                )
                .stringField(
                        "event_type",
                        "Optional event type: OBSERVATION (default), CONFIRMATION, CORRECTION, or UPDATE.",
                        false
                )
                .stringArrayField(
                        "entities",
                        "Optional key entities mentioned in this memory (e.g. ['订单服务', 'PostgreSQL', 'CDC']).",
                        false
                )
                .build();
    }

    @Override
    protected void validate(Request request) {
        requireNonBlank(request.content(), "content");
        parseOptionalEventType(request.eventType());
    }

    @Override
    protected Response execute(Request request) throws IOException {
        AddMemoryRequest addRequest = new AddMemoryRequest(
                request.content(),
                request.topic(),
                parseOptionalEventType(request.eventType()),
                request.entities(),
                "mcp"
        );
        MemoryEvent saved = engine.add(addRequest);
        return new Response(
                saved.id(),
                saved.topicKey(),
                saved.eventType().name(),
                saved.title(),
                saved.content(),
                saved.entities(),
                saved.occurredTime().start().toString(),
                saved.occurredTime().end().toString(),
                saved.occurredTime().precision().name(),
                saved.learnedAt().toString(),
                saved.confidence()
        );
    }

    private static EventType parseOptionalEventType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return EventType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid event_type '" + raw + "'. Allowed: OBSERVATION, CONFIRMATION, CORRECTION, UPDATE", e
            );
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(
            String content,
            String topic,
            @JsonProperty("event_type") String eventType,
            List<String> entities
    ) {
    }

    public record Response(
            String eventId,
            String topicKey,
            String eventType,
            String title,
            String content,
            List<String> entities,
            String occurredStart,
            String occurredEnd,
            String occurredPrecision,
            String learnedAt,
            double confidence
    ) {
    }
}
