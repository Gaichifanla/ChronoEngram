package com.jinjin.memory.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jinjin.memory.api.MemoryEngine;
import com.jinjin.memory.domain.AddMemoryRequest;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryStats;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SelectedMemory;
import com.jinjin.memory.domain.TimelineEntry;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresConfig;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Clean JSON REST API handler exposing {@link MemoryEngine} to the Web Console.
 */
public final class MemoryHttpHandler {
    private final MemoryEngine engine;
    private final ObjectMapper mapper;
    private final String namespace;
    private final String storageMode;

    public MemoryHttpHandler(MemoryEngine engine) {
        this.engine = engine;
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        boolean pg = PostgresConfig.isPostgresEnabled();
        this.storageMode = pg ? "PostgreSQL" : "JSONL";
        this.namespace = pg ? PostgresConfig.fromEnvironment().namespace() : "local";
    }

    public void handleStaticIndex(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try (InputStream stream = getClass().getResourceAsStream("/static/index.html")) {
            if (stream == null) {
                sendText(exchange, 404, "text/plain; charset=utf-8", "index.html not found");
                return;
            }
            byte[] bytes = stream.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    public void handleApi(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        String path = exchange.getRequestURI().getPath();
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());

        try {
            if ("GET".equals(method) && "/api/stats".equals(path)) {
                handleStats(exchange);
            } else if ("GET".equals(method) && "/api/recent".equals(path)) {
                int limit = parseInt(query.get("limit"), 20);
                handleRecent(exchange, Math.max(1, Math.min(100, limit)));
            } else if ("POST".equals(method) && "/api/memories".equals(path)) {
                handleAdd(exchange);
            } else if ("DELETE".equals(method) && path.startsWith("/api/memories/")) {
                String idPrefix = path.substring("/api/memories/".length()).trim();
                handleDelete(exchange, idPrefix);
            } else if ("POST".equals(method) && "/api/recall".equals(path)) {
                handleRecall(exchange);
            } else if ("GET".equals(method) && "/api/timeline".equals(path)) {
                handleTimeline(exchange, query.getOrDefault("topic", ""));
            } else {
                sendJson(exchange, 404, Map.of("error", "Endpoint not found: " + method + " " + path));
            }
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(exchange, 500, Map.of("error", e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    private void handleStats(HttpExchange exchange) throws IOException {
        MemoryStats stats = engine.stats();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("storageMode", storageMode);
        body.put("namespace", namespace);
        body.put("totalEvents", stats.totalRecords());
        body.put("activeEvents", stats.activeRecords());
        body.put("deletedEvents", stats.deletedRecords());
        body.put("withEmbedding", stats.withEmbedding());
        body.put("graphNodes", stats.graphNodes());
        body.put("graphLinks", stats.graphLinks());
        body.put("semanticServiceUp", stats.semanticServiceUp());
        sendJson(exchange, 200, body);
    }

    private void handleRecent(HttpExchange exchange, int limit) throws IOException {
        List<Map<String, Object>> items = engine.recent(limit).stream()
                .map(MemoryHttpHandler::toEventDto)
                .toList();
        sendJson(exchange, 200, Map.of("count", items.size(), "memories", items));
    }

    private void handleAdd(HttpExchange exchange) throws IOException {
        AddPayload payload = mapper.readValue(exchange.getRequestBody(), AddPayload.class);
        if (payload == null || payload.content() == null || payload.content().isBlank()) {
            throw new IllegalArgumentException("记忆内容不能为空");
        }
        EventType eventType = null;
        if (payload.eventType() != null && !payload.eventType().isBlank()) {
            eventType = EventType.valueOf(payload.eventType().trim().toUpperCase(Locale.ROOT));
        }
        MemoryEvent saved = engine.add(new AddMemoryRequest(
                payload.content(),
                payload.topic(),
                eventType,
                payload.entities(),
                "web-console"
        ));
        sendJson(exchange, 200, toEventDto(saved));
    }

    private void handleDelete(HttpExchange exchange, String idPrefix) throws IOException {
        if (idPrefix.isBlank()) {
            throw new IllegalArgumentException("缺少记忆 ID");
        }
        boolean deleted = engine.deleteByPrefix(idPrefix);
        sendJson(exchange, 200, Map.of("eventId", idPrefix, "deleted", deleted));
    }

    private void handleRecall(HttpExchange exchange) throws IOException {
        RecallPayload payload = mapper.readValue(exchange.getRequestBody(), RecallPayload.class);
        if (payload == null || payload.cue() == null || payload.cue().isBlank()) {
            throw new IllegalArgumentException("请输入召回线索");
        }
        int topK = payload.topK() == null ? RecallRequest.DEFAULT_TOP_K : payload.topK();
        int maxTokens = payload.maxTokens() == null ? RecallRequest.DEFAULT_MAX_TOKENS : payload.maxTokens();
        ContextPack pack = engine.selectContext(RecallRequest.of(payload.cue(), topK, maxTokens));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cue", pack.cue());
        body.put("abstained", pack.abstained());
        body.put("truncated", pack.truncated());
        body.put("totalEstimatedTokens", pack.totalEstimatedTokens());
        body.put("maxTokens", pack.maxTokens());
        body.put("selectedMemories", pack.selectedMemories().stream().map(MemoryHttpHandler::toSelectedDto).toList());
        sendJson(exchange, 200, body);
    }

    private void handleTimeline(HttpExchange exchange, String topic) throws IOException {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("请输入主题关键词");
        }
        List<Map<String, Object>> entries = engine.timeline(topic.trim()).stream()
                .map(MemoryHttpHandler::toTimelineDto)
                .toList();
        sendJson(exchange, 200, Map.of("topic", topic.trim(), "count", entries.size(), "entries", entries));
    }

    private static Map<String, Object> toEventDto(MemoryEvent e) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("eventId", e.id());
        map.put("topicKey", e.topicKey());
        map.put("eventType", e.eventType().name());
        map.put("title", e.title());
        map.put("content", e.content());
        map.put("tags", e.tags());
        map.put("entities", e.entities());
        map.put("hasEmbedding", e.hasEmbedding());
        map.put("occurredStart", e.occurredTime().start().toString());
        map.put("occurredEnd", e.occurredTime().end().toString());
        map.put("occurredPrecision", e.occurredTime().precision().name());
        map.put("learnedAt", e.learnedAt().toString());
        map.put("source", e.source());
        map.put("confidence", e.confidence());
        return map;
    }

    private static Map<String, Object> toSelectedDto(SelectedMemory m) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("eventId", m.eventId());
        map.put("topicKey", m.topicKey());
        map.put("eventType", m.eventType().name());
        map.put("originalContent", m.originalContent());
        map.put("occurredStart", m.occurredTime().start().toString());
        map.put("learnedAt", m.learnedAt().toString());
        map.put("source", m.source());
        map.put("score", m.score());
        map.put("confidence", m.confidence());
        map.put("matchReason", m.matchReason());
        map.put("estimatedTokens", m.estimatedTokens());
        map.put("superseded", m.isSuperseded());
        map.put("supersededByEventId", m.supersededByEventId());
        map.put("latestCorrectionContent", m.latestCorrectionContent());
        return map;
    }

    private static Map<String, Object> toTimelineDto(TimelineEntry entry) {
        Map<String, Object> map = toEventDto(entry.event());
        map.put("relationToPrevious", entry.relationToPrevious() == null ? "ROOT" : entry.relationToPrevious().name());
        return map;
    }

    private void sendJson(HttpExchange exchange, int status, Object data) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(data);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void sendText(HttpExchange exchange, int status, String contentType, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> result = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                result.put(k, v);
            }
        }
        return result;
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AddPayload(String content, String topic, String eventType, List<String> entities) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecallPayload(String cue, Integer topK, Integer maxTokens) {
    }
}
