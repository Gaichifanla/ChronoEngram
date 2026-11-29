package com.jinjin.memory.mcp.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Central registry for MCP tools. Replaces monolithic switch-case dispatch.
 */
public final class McpToolRegistry {
    private final Map<String, McpTool> toolsByName = new LinkedHashMap<>();

    public McpToolRegistry register(McpTool tool) {
        if (tool == null || tool.name() == null || tool.name().isBlank()) {
            throw new IllegalArgumentException("Tool and tool name must not be blank");
        }
        if (toolsByName.containsKey(tool.name())) {
            throw new IllegalStateException("Duplicate MCP tool registration: " + tool.name());
        }
        toolsByName.put(tool.name(), tool);
        return this;
    }

    public McpToolRegistry registerAll(Collection<? extends McpTool> tools) {
        for (McpTool tool : tools) {
            register(tool);
        }
        return this;
    }

    public ArrayNode listDefinitions(ObjectMapper mapper) {
        ArrayNode array = mapper.createArrayNode();
        for (McpTool tool : toolsByName.values()) {
            ObjectNode def = array.addObject();
            def.put("name", tool.name());
            def.put("description", tool.description());
            def.set("inputSchema", tool.inputSchema(mapper));
        }
        return array;
    }

    public String dispatch(String toolName, JsonNode arguments, ObjectMapper mapper) throws IOException {
        McpTool tool = toolsByName.get(toolName);
        if (tool == null) {
            throw new IllegalArgumentException("Unknown MCP tool: " + toolName);
        }
        return tool.invoke(arguments, mapper);
    }

    public int size() {
        return toolsByName.size();
    }
}
