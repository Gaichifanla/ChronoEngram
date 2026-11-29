package com.jinjin.memory.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jinjin.memory.api.MemoryEngine;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.mcp.core.AbstractMcpTool;
import com.jinjin.memory.mcp.core.JsonSchemaBuilder;

import java.io.IOException;
import java.util.List;

public final class MemoryRecentTool extends AbstractMcpTool<MemoryRecentTool.Request, MemoryRecentTool.Response> {
    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_LIMIT = 50;

    private final MemoryEngine engine;

    public MemoryRecentTool(MemoryEngine engine) {
        super(Request.class);
        this.engine = engine;
    }

    @Override
    public String name() {
        return "memory_recent";
    }

    @Override
    public String description() {
        return "List the most recently learned active memories in reverse chronological order. "
                + "Useful at the start of a new conversation to warm up recent user context.";
    }

    @Override
    public ObjectNode inputSchema(ObjectMapper mapper) {
        return JsonSchemaBuilder.object(mapper)
                .integerField("limit", "Maximum number of recent memories to return (default 10, max 50)", false)
                .build();
    }

    @Override
    protected Response execute(Request request) throws IOException {
        int limit = request.limit() == null ? DEFAULT_LIMIT : Math.max(1, Math.min(MAX_LIMIT, request.limit()));
        List<RecentItem> items = engine.recent(limit).stream()
                .map(MemoryRecentTool::toItem)
                .toList();
        return new Response(items.size(), items);
    }

    private static RecentItem toItem(MemoryEvent event) {
        return new RecentItem(
                event.id(),
                event.topicKey(),
                event.eventType().name(),
                event.content(),
                event.occurredTime().start().toString(),
                event.learnedAt().toString(),
                event.source(),
                event.confidence()
        );
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(Integer limit) {
    }

    public record Response(int count, List<RecentItem> memories) {
    }

    public record RecentItem(
            String eventId,
            String topicKey,
            String eventType,
            String content,
            String occurredStart,
            String learnedAt,
            String source,
            double confidence
    ) {
    }
}
