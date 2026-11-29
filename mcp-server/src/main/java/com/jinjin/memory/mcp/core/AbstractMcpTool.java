package com.jinjin.memory.mcp.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * Template-method base class enforcing a uniform API execution pipeline for every MCP tool:
 * <ol>
 *   <li>Deserialize JSON arguments into strongly-typed {@code REQ} DTO</li>
 *   <li>Run {@link #validate(Object)} constraint checks</li>
 *   <li>Execute {@link #execute(Object)} business logic returning {@code RESP}</li>
 *   <li>Serialize {@code RESP} uniformly into formatted JSON</li>
 * </ol>
 */
public abstract class AbstractMcpTool<REQ, RESP> implements McpTool {
    private final Class<REQ> requestType;

    protected AbstractMcpTool(Class<REQ> requestType) {
        this.requestType = requestType;
    }

    @Override
    public final String invoke(JsonNode rawArguments, ObjectMapper mapper) throws IOException {
        JsonNode safeArgs = (rawArguments == null || rawArguments.isNull())
                ? mapper.createObjectNode()
                : rawArguments;
        REQ request = deserialize(safeArgs, mapper);
        validate(request);
        RESP response = execute(request);
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(response);
    }

    protected void validate(REQ request) {
        // Optional hook for subclasses to enforce input invariants.
    }

    protected abstract RESP execute(REQ request) throws IOException;

    private REQ deserialize(JsonNode node, ObjectMapper mapper) {
        try {
            return mapper.treeToValue(node, requestType);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid arguments for tool '" + name() + "': " + e.getOriginalMessage(), e);
        }
    }

    protected static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required argument: " + fieldName);
        }
    }
}
