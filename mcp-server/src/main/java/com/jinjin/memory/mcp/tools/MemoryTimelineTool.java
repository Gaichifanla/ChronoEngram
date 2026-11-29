package com.jinjin.memory.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jinjin.memory.application.MemoryQueryService;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.TimelineEntry;
import com.jinjin.memory.mcp.core.AbstractMcpTool;
import com.jinjin.memory.mcp.core.JsonSchemaBuilder;

import java.io.IOException;
import java.util.List;

public final class MemoryTimelineTool extends AbstractMcpTool<MemoryTimelineTool.Request, MemoryTimelineTool.Response> {
    private final MemoryQueryService queryService;

    public MemoryTimelineTool(MemoryQueryService queryService) {
        super(Request.class);
        this.queryService = queryService;
    }

    @Override
    public String name() {
        return "memory_timeline";
    }

    @Override
    public String description() {
        return "Retrieve the chronological cognitive timeline (OBSERVATION -> CONFIRMATION / CORRECTION / UPDATE) for a topic.";
    }

    @Override
    public ObjectNode inputSchema(ObjectMapper mapper) {
        return JsonSchemaBuilder.object(mapper)
                .stringField("topic", "Topic key or keyword describing the event timeline", true)
                .build();
    }

    @Override
    protected void validate(Request request) {
        requireNonBlank(request.topic(), "topic");
    }

    @Override
    protected Response execute(Request request) throws IOException {
        String topic = request.topic().trim();
        List<EntryItem> items = queryService.timeline(topic).stream()
                .map(MemoryTimelineTool::toEntryItem)
                .toList();
        return new Response(topic, items.size(), items);
    }

    private static EntryItem toEntryItem(TimelineEntry entry) {
        MemoryEvent event = entry.event();
        return new EntryItem(
                event.id(),
                event.topicKey(),
                event.eventType().name(),
                entry.relationToPrevious() == null ? "ROOT" : entry.relationToPrevious().name(),
                event.content(),
                event.occurredTime().start().toString(),
                event.learnedAt().toString(),
                event.confidence()
        );
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(String topic) {
    }

    public record Response(String topic, int count, List<EntryItem> entries) {
    }

    public record EntryItem(
            String eventId,
            String topicKey,
            String eventType,
            String relationToPrevious,
            String content,
            String occurredStart,
            String learnedAt,
            double confidence
    ) {
    }
}
