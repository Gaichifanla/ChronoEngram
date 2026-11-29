package com.jinjin.memory.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jinjin.memory.api.MemoryEngine;
import com.jinjin.memory.application.MemoryRuntime;
import com.jinjin.memory.domain.AddMemoryRequest;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Clean JSON REST API handler exposing {@link MemoryEngine} to the Web Console.
 */
public final class MemoryHttpHandler {
    private final MemoryRuntime runtime;
    private final ObjectMapper mapper;
    private final String storageMode;

    public MemoryHttpHandler(MemoryRuntime runtime) {
        this.runtime = runtime;
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.storageMode = PostgresConfig.isPostgresEnabled() ? "PostgreSQL" : "JSONL";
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
        String ns = query.getOrDefault("ns", runtime.defaultNamespace());

        try {
            if ("GET".equals(method) && "/api/namespaces".equals(path)) {
                handleNamespaces(exchange);
                return;
            }
            MemoryEngine engine = runtime.engineForNamespace(ns);
            if ("GET".equals(method) && "/api/stats".equals(path)) {
                handleStats(exchange, engine, ns);
            } else if ("GET".equals(method) && "/api/recent".equals(path)) {
                int limit = parseInt(query.get("limit"), 20);
                handleRecent(exchange, engine, Math.max(1, Math.min(100, limit)));
            } else if ("POST".equals(method) && "/api/memories".equals(path)) {
                handleAdd(exchange, engine);
            } else if ("DELETE".equals(method) && path.startsWith("/api/memories/")) {
                String idPrefix = path.substring("/api/memories/".length()).trim();
                handleDelete(exchange, engine, idPrefix);
            } else if ("POST".equals(method) && "/api/recall".equals(path)) {
                handleRecall(exchange, engine);
            } else if ("GET".equals(method) && "/api/timeline".equals(path)) {
                handleTimeline(exchange, engine, query.getOrDefault("topic", ""));
            } else if ("GET".equals(method) && "/api/explorer".equals(path)) {
                handleExplorer(exchange, engine, query.getOrDefault("topic", ""), parseInt(query.get("limit"), 80));
            } else {
                sendJson(exchange, 404, Map.of("error", "Endpoint not found: " + method + " " + path));
            }
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(exchange, 500, Map.of("error", e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    private void handleNamespaces(HttpExchange exchange) throws IOException {
        Map<String, Long> counts = runtime.listNamespaces();
        List<Map<String, Object>> items = counts.entrySet().stream()
                .map(e -> Map.<String, Object>of("name", e.getKey(), "activeCount", e.getValue()))
                .toList();
        sendJson(exchange, 200, Map.of(
                "storageMode", storageMode,
                "defaultNamespace", runtime.defaultNamespace(),
                "namespaces", items
        ));
    }

    private void handleStats(HttpExchange exchange, MemoryEngine engine, String ns) throws IOException {
        MemoryStats stats = engine.stats();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("storageMode", storageMode);
        body.put("namespace", ns);
        body.put("totalEvents", stats.totalRecords());
        body.put("activeEvents", stats.activeRecords());
        body.put("deletedEvents", stats.deletedRecords());
        body.put("withEmbedding", stats.withEmbedding());
        body.put("graphNodes", stats.graphNodes());
        body.put("graphLinks", stats.graphLinks());
        body.put("semanticServiceUp", stats.semanticServiceUp());
        sendJson(exchange, 200, body);
    }

    private void handleRecent(HttpExchange exchange, MemoryEngine engine, int limit) throws IOException {
        List<Map<String, Object>> items = engine.recent(limit).stream()
                .map(MemoryHttpHandler::toEventDto)
                .toList();
        sendJson(exchange, 200, Map.of("count", items.size(), "memories", items));
    }

    private void handleAdd(HttpExchange exchange, MemoryEngine engine) throws IOException {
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

    private void handleDelete(HttpExchange exchange, MemoryEngine engine, String idPrefix) throws IOException {
        if (idPrefix.isBlank()) {
            throw new IllegalArgumentException("缺少记忆 ID");
        }
        boolean deleted = engine.deleteByPrefix(idPrefix);
        sendJson(exchange, 200, Map.of("eventId", idPrefix, "deleted", deleted));
    }

    private void handleRecall(HttpExchange exchange, MemoryEngine engine) throws IOException {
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

    private void handleTimeline(HttpExchange exchange, MemoryEngine engine, String topic) throws IOException {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("请输入主题关键词");
        }
        List<Map<String, Object>> entries = engine.timeline(topic.trim()).stream()
                .map(MemoryHttpHandler::toTimelineDto)
                .toList();
        sendJson(exchange, 200, Map.of("topic", topic.trim(), "count", entries.size(), "entries", entries));
    }

    private void handleExplorer(HttpExchange exchange, MemoryEngine engine, String topicFilter, int limit) throws IOException {
        List<MemoryEvent> events = engine.recent(Math.max(1, Math.min(200, limit)));
        String filter = topicFilter == null ? "" : topicFilter.trim().toLowerCase(Locale.ROOT);
        if (!filter.isBlank()) {
            events = events.stream()
                    .filter(e -> e.topicKey().toLowerCase(Locale.ROOT).contains(filter)
                            || e.content().toLowerCase(Locale.ROOT).contains(filter))
                    .toList();
        }

        List<MemoryEvent> ordered = events.stream()
                .sorted(Comparator.comparing((MemoryEvent e) -> e.occurredTime().start())
                        .thenComparing(MemoryEvent::learnedAt))
                .toList();

        Set<String> idSet = new HashSet<>();
        for (MemoryEvent e : ordered) {
            idSet.add(e.id());
        }

        // Directed pointers from stored timeline relations
        List<Map<String, Object>> pointers = new ArrayList<>();
        Map<String, List<Map<String, Object>>> prevMap = new HashMap<>();
        Map<String, List<Map<String, Object>>> nextMap = new HashMap<>();
        Set<String> seenEdges = new HashSet<>();

        for (MemoryEventRelation rel : engine.relations()) {
            if (!idSet.contains(rel.fromEventId()) || !idSet.contains(rel.toEventId())) {
                continue;
            }
            String edgeKey = rel.fromEventId() + "->" + rel.toEventId();
            if (!seenEdges.add(edgeKey)) {
                continue;
            }
            Map<String, Object> edge = Map.of(
                    "from", rel.fromEventId(),
                    "to", rel.toEventId(),
                    "type", rel.type().name(),
                    "topicKey", rel.topicKey(),
                    "confidence", rel.confidence()
            );
            pointers.add(edge);
            nextMap.computeIfAbsent(rel.fromEventId(), k -> new ArrayList<>()).add(edge);
            prevMap.computeIfAbsent(rel.toEventId(), k -> new ArrayList<>()).add(edge);
        }

        // Compute latest correction/update per topic for superseded marking
        Map<String, MemoryEvent> latestRevisionByTopic = new HashMap<>();
        for (MemoryEvent e : ordered) {
            if (e.topicKey() == null || e.topicKey().isBlank()) {
                continue;
            }
            if (e.eventType() == EventType.CORRECTION || e.eventType() == EventType.UPDATE) {
                MemoryEvent cur = latestRevisionByTopic.get(e.topicKey());
                if (cur == null || e.learnedAt().isAfter(cur.learnedAt())) {
                    latestRevisionByTopic.put(e.topicKey(), e);
                }
            }
        }

        // Enriched timeline nodes
        List<Map<String, Object>> timelineNodes = new ArrayList<>();
        Map<String, Map<String, Object>> nodeById = new LinkedHashMap<>();
        for (MemoryEvent e : ordered) {
            Map<String, Object> dto = toEventDto(e);
            dto.put("schemaLabel", e.schemaLabel().isBlank() ? "通用记忆" : e.schemaLabel());
            dto.put("themeLabel", e.themeLabel().isBlank()
                    ? (e.tags().isEmpty() ? "默认分类" : e.tags().getFirst())
                    : e.themeLabel());
            dto.put("prevPointers", prevMap.getOrDefault(e.id(), List.of()));
            dto.put("nextPointers", nextMap.getOrDefault(e.id(), List.of()));

            MemoryEvent latestRev = latestRevisionByTopic.get(e.topicKey());
            boolean superseded = latestRev != null
                    && !latestRev.id().equals(e.id())
                    && latestRev.learnedAt().isAfter(e.learnedAt());
            dto.put("superseded", superseded);
            dto.put("supersededByEventId", superseded ? latestRev.id() : "");
            timelineNodes.add(dto);
            nodeById.put(e.id(), dto);
        }

        // Build hierarchical summary tree: Schema -> Theme -> Topic -> Leaves
        Map<String, Map<String, Map<String, List<Map<String, Object>>>>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> node : timelineNodes) {
            String schema = String.valueOf(node.get("schemaLabel"));
            String theme = String.valueOf(node.get("themeLabel"));
            String topic = String.valueOf(node.get("topicKey"));
            if (topic.isBlank()) {
                topic = "未归类事件";
            }
            grouped.computeIfAbsent(schema, k -> new LinkedHashMap<>())
                    .computeIfAbsent(theme, k -> new LinkedHashMap<>())
                    .computeIfAbsent(topic, k -> new ArrayList<>())
                    .add(node);
        }

        List<Map<String, Object>> tree = new ArrayList<>();
        for (var schemaEntry : grouped.entrySet()) {
            List<Map<String, Object>> themeChildren = new ArrayList<>();
            int schemaCount = 0;
            for (var themeEntry : schemaEntry.getValue().entrySet()) {
                List<Map<String, Object>> topicChildren = new ArrayList<>();
                int themeCount = 0;
                for (var topicEntry : themeEntry.getValue().entrySet()) {
                    List<Map<String, Object>> leaves = topicEntry.getValue();
                    themeCount += leaves.size();
                    MemoryEvent rev = latestRevisionByTopic.get(topicEntry.getKey());
                    String summary = rev != null
                            ? "最新更正：" + rev.content()
                            : String.valueOf(leaves.getLast().get("content"));
                    Map<String, Object> topicNode = new LinkedHashMap<>();
                    topicNode.put("level", "TOPIC");
                    topicNode.put("label", topicEntry.getKey());
                    topicNode.put("summary", summary);
                    topicNode.put("hasCorrection", rev != null);
                    topicNode.put("count", leaves.size());
                    topicNode.put("leaves", leaves);
                    topicChildren.add(topicNode);
                }
                schemaCount += themeCount;
                Map<String, Object> themeNode = new LinkedHashMap<>();
                themeNode.put("level", "THEME");
                themeNode.put("label", themeEntry.getKey());
                themeNode.put("summary", topicChildren.size() + " 个主题分支 · 共 " + themeCount + " 条记忆叶子");
                themeNode.put("count", themeCount);
                themeNode.put("children", topicChildren);
                themeChildren.add(themeNode);
            }
            Map<String, Object> schemaNode = new LinkedHashMap<>();
            schemaNode.put("level", "SCHEMA");
            schemaNode.put("label", schemaEntry.getKey());
            schemaNode.put("summary", themeChildren.size() + " 个领域分类 · 共 " + schemaCount + " 条记忆");
            schemaNode.put("count", schemaCount);
            schemaNode.put("children", themeChildren);
            tree.add(schemaNode);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("topicFilter", topicFilter == null ? "" : topicFilter.trim());
        response.put("nodeCount", timelineNodes.size());
        response.put("pointerCount", pointers.size());
        response.put("timeline", timelineNodes);
        response.put("pointers", pointers);
        response.put("tree", tree);
        sendJson(exchange, 200, response);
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
