package com.jinjin.memory.mcp.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Fluent builder for MCP tool JSON Schema definitions.
 */
public final class JsonSchemaBuilder {
    private final ObjectNode root;
    private final ObjectNode properties;
    private ArrayNode required;

    private JsonSchemaBuilder(ObjectMapper mapper) {
        this.root = mapper.createObjectNode();
        this.root.put("type", "object");
        this.properties = this.root.putObject("properties");
    }

    public static JsonSchemaBuilder object(ObjectMapper mapper) {
        return new JsonSchemaBuilder(mapper);
    }

    public JsonSchemaBuilder stringField(String name, String description, boolean isRequired) {
        properties.putObject(name).put("type", "string").put("description", description);
        if (isRequired) {
            addRequired(name);
        }
        return this;
    }

    public JsonSchemaBuilder integerField(String name, String description, boolean isRequired) {
        properties.putObject(name).put("type", "integer").put("description", description);
        if (isRequired) {
            addRequired(name);
        }
        return this;
    }

    public JsonSchemaBuilder numberField(String name, String description, boolean isRequired) {
        properties.putObject(name).put("type", "number").put("description", description);
        if (isRequired) {
            addRequired(name);
        }
        return this;
    }

    public JsonSchemaBuilder stringArrayField(String name, String description, boolean isRequired) {
        ObjectNode field = properties.putObject(name);
        field.put("type", "array").put("description", description);
        field.putObject("items").put("type", "string");
        if (isRequired) {
            addRequired(name);
        }
        return this;
    }

    public ObjectNode build() {
        return root;
    }

    private void addRequired(String name) {
        if (required == null) {
            required = root.putArray("required");
        }
        required.add(name);
    }
}
