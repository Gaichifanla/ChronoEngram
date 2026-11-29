package com.jinjin.memory.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jinjin.memory.api.MemoryEngine;
import com.jinjin.memory.mcp.core.AbstractMcpTool;
import com.jinjin.memory.mcp.core.JsonSchemaBuilder;

import java.io.IOException;

public final class MemoryForgetTool extends AbstractMcpTool<MemoryForgetTool.Request, MemoryForgetTool.Response> {
    private final MemoryEngine engine;

    public MemoryForgetTool(MemoryEngine engine) {
        super(Request.class);
        this.engine = engine;
    }

    @Override
    public String name() {
        return "memory_forget";
    }

    @Override
    public String description() {
        return "Soft-delete an active memory event by its event_id (or unique prefix). "
                + "Use when the user explicitly asks to forget or remove a wrong/unwanted memory.";
    }

    @Override
    public ObjectNode inputSchema(ObjectMapper mapper) {
        return JsonSchemaBuilder.object(mapper)
                .stringField("event_id", "The eventId (or prefix) of the memory to soft-delete", true)
                .build();
    }

    @Override
    protected void validate(Request request) {
        requireNonBlank(request.eventId(), "event_id");
    }

    @Override
    protected Response execute(Request request) throws IOException {
        String prefix = request.eventId().trim();
        boolean deleted = engine.deleteByPrefix(prefix);
        return new Response(prefix, deleted);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(@JsonProperty("event_id") String eventId) {
    }

    public record Response(String eventId, boolean deleted) {
    }
}
