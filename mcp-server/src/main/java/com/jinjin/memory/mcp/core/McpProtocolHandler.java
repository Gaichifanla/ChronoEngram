package com.jinjin.memory.mcp.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Optional;

/**
 * Pure JSON-RPC 2.0 / MCP (2024-11-05) protocol dispatcher.
 * Knows nothing about concrete memory tools; delegates all tool listing and execution to {@link McpToolRegistry}.
 */
public final class McpProtocolHandler {
    public static final String PROTOCOL_VERSION = "2024-11-05";
    public static final String SERVER_NAME = "chrono-engram-mcp";
    public static final String SERVER_VERSION = "1.0.0";

    private final McpToolRegistry registry;
    private final ObjectMapper mapper;

    public McpProtocolHandler(McpToolRegistry registry, ObjectMapper mapper) {
        this.registry = registry;
        this.mapper = mapper;
    }

    public Optional<String> handleMessage(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Optional.empty();
        }
        JsonNode request;
        try {
            request = mapper.readTree(rawJson);
        } catch (Exception e) {
            return Optional.of(errorResponse(null, -32700, "Parse error: " + e.getMessage()));
        }

        JsonNode id = request.get("id");
        String method = request.path("method").asText("");
        JsonNode params = request.get("params");

        if (id == null || id.isNull()) {
            return Optional.empty();
        }

        try {
            return switch (method) {
                case "initialize" -> Optional.of(successResponse(id, initializeResult()));
                case "ping" -> Optional.of(successResponse(id, mapper.createObjectNode()));
                case "tools/list" -> Optional.of(successResponse(id, toolsListResult()));
                case "tools/call" -> Optional.of(successResponse(id, toolsCallResult(params)));
                default -> Optional.of(errorResponse(id, -32601, "Method not found: " + method));
            };
        } catch (IllegalArgumentException e) {
            return Optional.of(errorResponse(id, -32602, e.getMessage()));
        } catch (Exception e) {
            return Optional.of(errorResponse(id, -32603, "Internal error: " + e.getMessage()));
        }
    }

    private ObjectNode initializeResult() {
        ObjectNode result = mapper.createObjectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);
        ObjectNode capabilities = result.putObject("capabilities");
        capabilities.putObject("tools").put("listChanged", false);
        ObjectNode serverInfo = result.putObject("serverInfo");
        serverInfo.put("name", SERVER_NAME);
        serverInfo.put("version", SERVER_VERSION);
        return result;
    }

    private ObjectNode toolsListResult() {
        ObjectNode result = mapper.createObjectNode();
        result.set("tools", registry.listDefinitions(mapper));
        return result;
    }

    private ObjectNode toolsCallResult(JsonNode params) {
        String toolName = params == null ? "" : params.path("name").asText("");
        JsonNode arguments = params == null ? null : params.get("arguments");

        ObjectNode result = mapper.createObjectNode();
        ArrayNode content = result.putArray("content");
        ObjectNode textItem = content.addObject();
        textItem.put("type", "text");
        try {
            String output = registry.dispatch(toolName, arguments, mapper);
            textItem.put("text", output);
            result.put("isError", false);
        } catch (Exception e) {
            textItem.put("text", "Error executing " + toolName + ": " + e.getMessage());
            result.put("isError", true);
        }
        return result;
    }

    private String successResponse(JsonNode id, JsonNode result) {
        ObjectNode resp = mapper.createObjectNode();
        resp.put("jsonrpc", "2.0");
        resp.set("id", id);
        resp.set("result", result);
        return resp.toString();
    }

    private String errorResponse(JsonNode id, int code, String message) {
        ObjectNode resp = mapper.createObjectNode();
        resp.put("jsonrpc", "2.0");
        if (id != null) {
            resp.set("id", id);
        } else {
            resp.putNull("id");
        }
        ObjectNode error = resp.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return resp.toString();
    }
}
