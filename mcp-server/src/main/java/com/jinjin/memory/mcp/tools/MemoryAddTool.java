package com.jinjin.memory.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jinjin.memory.application.MemoryCommandService;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.mcp.core.AbstractMcpTool;
import com.jinjin.memory.mcp.core.JsonSchemaBuilder;

import java.io.IOException;

public final class MemoryAddTool extends AbstractMcpTool<MemoryAddTool.Request, MemoryAddTool.Response> {
    private final MemoryCommandService commandService;

    public MemoryAddTool(MemoryCommandService commandService) {
        super(Request.class);
        this.commandService = commandService;
    }

    @Override
    public String name() {
        return "memory_add";
    }

    @Override
    public String description() {
        return "Store a new immutable bi-temporal memory event (observation, confirmation, correction, or update). "
                + "Automatically parses occurred time vs learned time and links it to the topic timeline.";
    }

    @Override
    public ObjectNode inputSchema(ObjectMapper mapper) {
        return JsonSchemaBuilder.object(mapper)
                .stringField(
                        "content",
                        "Natural language memory content (e.g. '张三上周一离职，我今天才知道。' or '更正：张三实际离职日期是2026年11月18日。')",
                        true
                )
                .build();
    }

    @Override
    protected void validate(Request request) {
        requireNonBlank(request.content(), "content");
    }

    @Override
    protected Response execute(Request request) throws IOException {
        MemoryEvent saved = commandService.add(request.content().trim());
        return new Response(
                saved.id(),
                saved.topicKey(),
                saved.eventType().name(),
                saved.title(),
                saved.content(),
                saved.occurredTime().start().toString(),
                saved.occurredTime().end().toString(),
                saved.occurredTime().precision().name(),
                saved.learnedAt().toString(),
                saved.confidence()
        );
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(String content) {
    }

    public record Response(
            String eventId,
            String topicKey,
            String eventType,
            String title,
            String content,
            String occurredStart,
            String occurredEnd,
            String occurredPrecision,
            String learnedAt,
            double confidence
    ) {
    }
}
