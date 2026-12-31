package com.jinjin.memory.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jinjin.memory.api.MemoryEngine;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.RecallMode;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SelectedMemory;
import com.jinjin.memory.mcp.core.AbstractMcpTool;
import com.jinjin.memory.mcp.core.JsonSchemaBuilder;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class MemoryRecallTool extends AbstractMcpTool<MemoryRecallTool.Request, MemoryRecallTool.Response> {
    private final MemoryEngine engine;

    public MemoryRecallTool(MemoryEngine engine) {
        super(Request.class);
        this.engine = engine;
    }

    @Override
    public String name() {
        return "memory_recall";
    }

    @Override
    public String description() {
        return "Recall top-K relevant memories as a structured ContextPack under a token budget using sparse associative spreading. "
                + "Supports FAST/DEEP depth control, relation_kinds perspectives (CO_OCCUR/TEMPORAL/CORRECTION), "
                + "multi-entity cues, and tag/event_type/temporal filters. Automatically promotes latest timeline corrections and abstains on weak evidence.";
    }

    @Override
    public ObjectNode inputSchema(ObjectMapper mapper) {
        return JsonSchemaBuilder.object(mapper)
                .stringField("cue", "Recall cue: question, statement, or keywords (optional when entities or temporal filters are provided)", false)
                .integerField("top_k", "Maximum number of memories to return (default 5)", false)
                .integerField("max_tokens", "Maximum estimated token budget for the ContextPack (default 1500)", false)
                .stringField("mode", "Associative spreading depth: AUTO (default), FAST (2 hops), or DEEP (3 hops)", false)
                .stringArrayField("relation_kinds", "Optional synapse perspective filter: CO_OCCUR, TEMPORAL, CORRECTION", false)
                .stringArrayField("entities", "Optional explicit multi-entity seed cues for joint associative spreading", false)
                .stringArrayField("tags", "Optional hard filter requiring at least one matching tag", false)
                .stringArrayField("event_types", "Optional hard filter on event types: OBSERVATION, ACTION, CONFIRMATION, CORRECTION, UPDATE, RECALL", false)
                .stringField("source", "Optional source filter (e.g. user, mcp-client, web-console)", false)
                .numberField("min_confidence", "Optional minimum confidence threshold in [0.0, 1.0]", false)
                .stringField("occurred_from", "Optional ISO-8601 start timestamp filter on occurredTime", false)
                .stringField("occurred_to", "Optional ISO-8601 end timestamp filter on occurredTime", false)
                .build();
    }

    @Override
    protected void validate(Request request) {
        boolean hasCue = request.cue() != null && !request.cue().isBlank();
        boolean hasEntities = request.entities() != null && request.entities().stream().anyMatch(e -> e != null && !e.isBlank());
        boolean hasTime = (request.occurredFrom() != null && !request.occurredFrom().isBlank())
                || (request.occurredTo() != null && !request.occurredTo().isBlank());
        if (!hasCue && !hasEntities && !hasTime) {
            throw new IllegalArgumentException(
                    "At least one of 'cue', 'entities', or a temporal filter ('occurred_from'/'occurred_to') is required"
            );
        }
        parseOptionalInstant(request.occurredFrom(), "occurred_from");
        parseOptionalInstant(request.occurredTo(), "occurred_to");
        RecallMode.parse(request.mode());
        parseEventTypes(request.eventTypes());
        // Validate relation_kinds via RecallRequest normalization
        RecallRequest.builder().relationKinds(request.relationKinds()).build();
    }

    @Override
    protected Response execute(Request request) throws IOException {
        int topK = request.topK() == null ? RecallRequest.DEFAULT_TOP_K : request.topK();
        int maxTokens = request.maxTokens() == null ? RecallRequest.DEFAULT_MAX_TOKENS : request.maxTokens();
        RecallRequest recallRequest = RecallRequest.builder()
                .cue(request.cue())
                .topK(topK)
                .maxTokens(maxTokens)
                .occurredFrom(parseOptionalInstant(request.occurredFrom(), "occurred_from"))
                .occurredTo(parseOptionalInstant(request.occurredTo(), "occurred_to"))
                .sourceFilter(request.source())
                .minConfidence(request.minConfidence() == null ? 0.0 : request.minConfidence())
                .mode(RecallMode.parse(request.mode()))
                .relationKinds(request.relationKinds())
                .entityCues(request.entities())
                .requiredTags(request.tags())
                .eventTypes(parseEventTypes(request.eventTypes()))
                .build();

        ContextPack pack = engine.selectContext(recallRequest);
        List<MemoryItem> items = pack.selectedMemories().stream()
                .map(MemoryRecallTool::toItem)
                .toList();
        return new Response(
                pack.cue(),
                pack.abstained(),
                pack.truncated(),
                pack.totalEstimatedTokens(),
                pack.maxTokens(),
                items
        );
    }

    private static Set<EventType> parseEventTypes(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<EventType> parsed = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            try {
                parsed.add(EventType.valueOf(item.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "Invalid event_type '" + item + "'. Supported: OBSERVATION, ACTION, CONFIRMATION, CORRECTION, UPDATE, RECALL"
                );
            }
        }
        return parsed;
    }

    private static MemoryItem toItem(SelectedMemory item) {
        return new MemoryItem(
                item.eventId(),
                item.topicKey(),
                item.eventType().name(),
                item.originalContent(),
                item.occurredTime().start().toString(),
                item.occurredTime().end().toString(),
                item.learnedAt().toString(),
                item.source(),
                item.score(),
                item.confidence(),
                item.matchReason(),
                item.recallPath(),
                item.estimatedTokens(),
                item.isSuperseded(),
                item.isSuperseded() ? item.supersededByEventId() : null,
                item.isSuperseded() ? item.latestCorrectionContent() : null
        );
    }

    private static Instant parseOptionalInstant(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid ISO-8601 timestamp for '" + fieldName + "': " + raw, e);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(
            String cue,
            @JsonProperty("top_k") Integer topK,
            @JsonProperty("max_tokens") Integer maxTokens,
            String mode,
            @JsonProperty("relation_kinds") List<String> relationKinds,
            List<String> entities,
            List<String> tags,
            @JsonProperty("event_types") List<String> eventTypes,
            String source,
            @JsonProperty("min_confidence") Double minConfidence,
            @JsonProperty("occurred_from") String occurredFrom,
            @JsonProperty("occurred_to") String occurredTo
    ) {
    }

    public record Response(
            String cue,
            boolean abstained,
            boolean truncated,
            int totalEstimatedTokens,
            int maxTokens,
            List<MemoryItem> selectedMemories
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MemoryItem(
            String eventId,
            String topicKey,
            String eventType,
            String originalContent,
            String occurredStart,
            String occurredEnd,
            String learnedAt,
            String source,
            double score,
            double confidence,
            String matchReason,
            List<String> recallPath,
            int estimatedTokens,
            boolean superseded,
            String supersededByEventId,
            String latestCorrectionContent
    ) {
    }
}
