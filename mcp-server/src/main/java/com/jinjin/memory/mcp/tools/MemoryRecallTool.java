package com.jinjin.memory.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jinjin.memory.application.MemoryQueryService;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SelectedMemory;
import com.jinjin.memory.mcp.core.AbstractMcpTool;
import com.jinjin.memory.mcp.core.JsonSchemaBuilder;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;

public final class MemoryRecallTool extends AbstractMcpTool<MemoryRecallTool.Request, MemoryRecallTool.Response> {
    private final MemoryQueryService queryService;

    public MemoryRecallTool(MemoryQueryService queryService) {
        super(Request.class);
        this.queryService = queryService;
    }

    @Override
    public String name() {
        return "memory_recall";
    }

    @Override
    public String description() {
        return "Recall top-K relevant memories as a structured ContextPack under a token budget. "
                + "Automatically promotes latest timeline corrections, marks superseded facts, and abstains when evidence is insufficient.";
    }

    @Override
    public ObjectNode inputSchema(ObjectMapper mapper) {
        return JsonSchemaBuilder.object(mapper)
                .stringField("cue", "Recall cue: question, statement, or keywords", true)
                .integerField("top_k", "Maximum number of memories to return (default 5)", false)
                .integerField("max_tokens", "Maximum estimated token budget for the ContextPack (default 1500)", false)
                .stringField("occurred_from", "Optional ISO-8601 start timestamp filter on occurredTime", false)
                .stringField("occurred_to", "Optional ISO-8601 end timestamp filter on occurredTime", false)
                .build();
    }

    @Override
    protected void validate(Request request) {
        boolean hasCue = request.cue() != null && !request.cue().isBlank();
        boolean hasTime = (request.occurredFrom() != null && !request.occurredFrom().isBlank())
                || (request.occurredTo() != null && !request.occurredTo().isBlank());
        if (!hasCue && !hasTime) {
            throw new IllegalArgumentException("Either 'cue' or a temporal filter ('occurred_from'/'occurred_to') is required");
        }
        parseOptionalInstant(request.occurredFrom(), "occurred_from");
        parseOptionalInstant(request.occurredTo(), "occurred_to");
    }

    @Override
    protected Response execute(Request request) throws IOException {
        int topK = request.topK() == null ? RecallRequest.DEFAULT_TOP_K : request.topK();
        int maxTokens = request.maxTokens() == null ? RecallRequest.DEFAULT_MAX_TOKENS : request.maxTokens();
        RecallRequest recallRequest = new RecallRequest(
                request.cue(),
                topK,
                maxTokens,
                parseOptionalInstant(request.occurredFrom(), "occurred_from"),
                parseOptionalInstant(request.occurredTo(), "occurred_to"),
                "",
                0.0
        );

        ContextPack pack = queryService.selectContext(recallRequest);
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
            int estimatedTokens,
            boolean superseded,
            String supersededByEventId,
            String latestCorrectionContent
    ) {
    }
}
