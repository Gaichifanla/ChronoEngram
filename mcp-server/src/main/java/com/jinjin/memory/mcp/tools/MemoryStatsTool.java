package com.jinjin.memory.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jinjin.memory.application.MemoryQueryService;
import com.jinjin.memory.domain.MemoryStats;
import com.jinjin.memory.mcp.core.AbstractMcpTool;
import com.jinjin.memory.mcp.core.JsonSchemaBuilder;

import java.io.IOException;

public final class MemoryStatsTool extends AbstractMcpTool<MemoryStatsTool.Request, MemoryStatsTool.Response> {
    private final MemoryQueryService queryService;

    public MemoryStatsTool(MemoryQueryService queryService) {
        super(Request.class);
        this.queryService = queryService;
    }

    @Override
    public String name() {
        return "memory_stats";
    }

    @Override
    public String description() {
        return "Return current statistics of the ChronoEngram memory database (event counts, graph nodes, index status).";
    }

    @Override
    public ObjectNode inputSchema(ObjectMapper mapper) {
        return JsonSchemaBuilder.object(mapper).build();
    }

    @Override
    protected Response execute(Request request) throws IOException {
        MemoryStats stats = queryService.stats();
        return new Response(
                stats.totalRecords(),
                stats.activeRecords(),
                stats.deletedRecords(),
                stats.withEmbedding(),
                stats.graphNodes(),
                stats.graphLinks(),
                stats.semanticServiceUp()
        );
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request() {
    }

    public record Response(
            long totalEvents,
            long activeEvents,
            long deletedEvents,
            long eventsWithEmbedding,
            long graphNodes,
            long graphLinks,
            boolean semanticServiceAvailable
    ) {
    }
}
