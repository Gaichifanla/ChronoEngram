package com.jinjin.memory.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jinjin.memory.application.MemoryCommandService;
import com.jinjin.memory.application.MemoryQueryService;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryStats;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SelectedMemory;
import com.jinjin.memory.domain.TimelineEntry;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

/**
 * Defines and executes the MCP tools backed by ChronoEngram core services.
 */
public class MemoryMcpTools {
    private final MemoryCommandService commandService;
    private final MemoryQueryService queryService;
    private final ObjectMapper mapper;

    public MemoryMcpTools(
            MemoryCommandService commandService,
            MemoryQueryService queryService,
            ObjectMapper mapper
    ) {
        this.commandService = commandService;
        this.queryService = queryService;
        this.mapper = mapper;
    }

    public ArrayNode listToolDefinitions() {
        ArrayNode tools = mapper.createArrayNode();

        tools.add(toolDefinition(
                "memory_add",
                "Store a new immutable bi-temporal memory event (observation, confirmation, correction, or update). "
                        + "Automatically parses occurred time vs learned time and links it to the topic timeline.",
                schema -> {
                    ObjectNode props = schema.putObject("properties");
                    props.putObject("content")
                            .put("type", "string")
                            .put("description", "Natural language memory content (e.g. '张三上周一离职，我今天才知道。' or '更正：张三实际离职日期是2026年11月18日。')");
                    schema.putArray("required").add("content");
                }
        ));

        tools.add(toolDefinition(
                "memory_recall",
                "Recall top-K relevant memories as a structured ContextPack under a token budget. "
                        + "Automatically promotes latest timeline corrections, marks superseded facts, and abstains when evidence is insufficient.",
                schema -> {
                    ObjectNode props = schema.putObject("properties");
                    props.putObject("cue")
                            .put("type", "string")
                            .put("description", "Recall cue: question, statement, or keywords");
                    props.putObject("top_k")
                            .put("type", "integer")
                            .put("description", "Maximum number of memories to return (default 5)");
                    props.putObject("max_tokens")
                            .put("type", "integer")
                            .put("description", "Maximum estimated token budget for the ContextPack (default 1500)");
                    props.putObject("occurred_from")
                            .put("type", "string")
                            .put("description", "Optional ISO-8601 start timestamp filter on occurredTime");
                    props.putObject("occurred_to")
                            .put("type", "string")
                            .put("description", "Optional ISO-8601 end timestamp filter on occurredTime");
                    schema.putArray("required").add("cue");
                }
        ));

        tools.add(toolDefinition(
                "memory_timeline",
                "Retrieve the chronological cognitive timeline (OBSERVATION -> CONFIRMATION / CORRECTION / UPDATE) for a topic.",
                schema -> {
                    ObjectNode props = schema.putObject("properties");
                    props.putObject("topic")
                            .put("type", "string")
                            .put("description", "Topic key or keyword describing the event timeline");
                    schema.putArray("required").add("topic");
                }
        ));

        tools.add(toolDefinition(
                "memory_stats",
                "Return current statistics of the ChronoEngram memory database (event counts, graph nodes, index status).",
                schema -> schema.putObject("properties")
        ));

        return tools;
    }

    public String callTool(String name, JsonNode arguments) throws IOException {
        JsonNode args = arguments == null ? mapper.createObjectNode() : arguments;
        return switch (name) {
            case "memory_add" -> handleAdd(args);
            case "memory_recall" -> handleRecall(args);
            case "memory_timeline" -> handleTimeline(args);
            case "memory_stats" -> handleStats();
            default -> throw new IllegalArgumentException("Unknown MCP tool: " + name);
        };
    }

    private String handleAdd(JsonNode args) throws IOException {
        String content = textArg(args, "content");
        if (content.isBlank()) {
            throw new IllegalArgumentException("Missing required argument: content");
        }
        MemoryEvent saved = commandService.add(content);
        ObjectNode result = mapper.createObjectNode();
        result.put("eventId", saved.id());
        result.put("topicKey", saved.topicKey());
        result.put("eventType", saved.eventType().name());
        result.put("title", saved.title());
        result.put("content", saved.content());
        result.put("occurredStart", saved.occurredTime().start().toString());
        result.put("occurredEnd", saved.occurredTime().end().toString());
        result.put("occurredPrecision", saved.occurredTime().precision().name());
        result.put("learnedAt", saved.learnedAt().toString());
        result.put("confidence", saved.confidence());
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result);
    }

    private String handleRecall(JsonNode args) throws IOException {
        String cue = textArg(args, "cue");
        int topK = intArg(args, "top_k", RecallRequest.DEFAULT_TOP_K);
        int maxTokens = intArg(args, "max_tokens", RecallRequest.DEFAULT_MAX_TOKENS);
        Instant occurredFrom = instantArg(args, "occurred_from");
        Instant occurredTo = instantArg(args, "occurred_to");

        RecallRequest request = new RecallRequest(cue, topK, maxTokens, occurredFrom, occurredTo, "", 0.0);
        ContextPack pack = queryService.selectContext(request);

        ObjectNode result = mapper.createObjectNode();
        result.put("cue", pack.cue());
        result.put("abstained", pack.abstained());
        result.put("truncated", pack.truncated());
        result.put("totalEstimatedTokens", pack.totalEstimatedTokens());
        result.put("maxTokens", pack.maxTokens());

        ArrayNode memories = result.putArray("selectedMemories");
        for (SelectedMemory item : pack.selectedMemories()) {
            ObjectNode node = memories.addObject();
            node.put("eventId", item.eventId());
            node.put("topicKey", item.topicKey());
            node.put("eventType", item.eventType().name());
            node.put("originalContent", item.originalContent());
            node.put("occurredStart", item.occurredTime().start().toString());
            node.put("occurredEnd", item.occurredTime().end().toString());
            node.put("learnedAt", item.learnedAt().toString());
            node.put("source", item.source());
            node.put("score", item.score());
            node.put("confidence", item.confidence());
            node.put("matchReason", item.matchReason());
            node.put("estimatedTokens", item.estimatedTokens());
            node.put("superseded", item.isSuperseded());
            if (item.isSuperseded()) {
                node.put("supersededByEventId", item.supersededByEventId());
                node.put("latestCorrectionContent", item.latestCorrectionContent());
            }
        }
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result);
    }

    private String handleTimeline(JsonNode args) throws IOException {
        String topic = textArg(args, "topic");
        if (topic.isBlank()) {
            throw new IllegalArgumentException("Missing required argument: topic");
        }
        List<TimelineEntry> entries = queryService.timeline(topic);
        ObjectNode result = mapper.createObjectNode();
        result.put("topic", topic);
        result.put("count", entries.size());
        ArrayNode items = result.putArray("entries");
        for (TimelineEntry entry : entries) {
            MemoryEvent event = entry.event();
            ObjectNode node = items.addObject();
            node.put("eventId", event.id());
            node.put("topicKey", event.topicKey());
            node.put("eventType", event.eventType().name());
            node.put("relationToPrevious", entry.relationToPrevious() == null ? "ROOT" : entry.relationToPrevious().name());
            node.put("content", event.content());
            node.put("occurredStart", event.occurredTime().start().toString());
            node.put("learnedAt", event.learnedAt().toString());
            node.put("confidence", event.confidence());
        }
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result);
    }

    private String handleStats() throws IOException {
        MemoryStats stats = queryService.stats();
        ObjectNode result = mapper.createObjectNode();
        result.put("totalEvents", stats.totalRecords());
        result.put("activeEvents", stats.activeRecords());
        result.put("deletedEvents", stats.deletedRecords());
        result.put("eventsWithEmbedding", stats.withEmbedding());
        result.put("graphNodes", stats.graphNodes());
        result.put("graphLinks", stats.graphLinks());
        result.put("semanticServiceAvailable", stats.semanticServiceUp());
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result);
    }

    private ObjectNode toolDefinition(String name, String description, java.util.function.Consumer<ObjectNode> schemaBuilder) {
        ObjectNode tool = mapper.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);
        ObjectNode inputSchema = tool.putObject("inputSchema");
        inputSchema.put("type", "object");
        schemaBuilder.accept(inputSchema);
        return tool;
    }

    private static String textArg(JsonNode args, String field) {
        JsonNode node = args.get(field);
        return node == null || node.isNull() ? "" : node.asText("").trim();
    }

    private static int intArg(JsonNode args, String field, int fallback) {
        JsonNode node = args.get(field);
        return (node != null && node.isNumber()) ? node.asInt(fallback) : fallback;
    }

    private static Instant instantArg(JsonNode args, String field) {
        String raw = textArg(args, field);
        if (raw.isBlank()) {
            return null;
        }
        return Instant.parse(raw);
    }
}
