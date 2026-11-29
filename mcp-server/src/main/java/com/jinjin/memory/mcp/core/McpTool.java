package com.jinjin.memory.mcp.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;

/**
 * Contract for every MCP tool exposed to LLMs.
 * Implementations are registered in {@link McpToolRegistry} and invoked through a unified lifecycle.
 */
public interface McpTool {
    String name();

    String description();

    ObjectNode inputSchema(ObjectMapper mapper);

    String invoke(JsonNode rawArguments, ObjectMapper mapper) throws IOException;
}
